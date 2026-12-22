package io.hyperfoil.tools.h5m.cli;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.h5m.svc.ValueService;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalPropertiesReader;
import io.hyperfoil.tools.h5m.api.Folder;
import io.hyperfoil.tools.h5m.api.svc.ProcessingServiceInterface;
import io.hyperfoil.tools.h5m.svc.FolderService;
import io.hyperfoil.tools.h5m.svc.WorkService;
import jakarta.inject.Inject;

import org.aesh.command.Command;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;
import org.aesh.readline.prompt.Prompt;


import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@CommandDefinition(name = "load-runs", description = "Import run data from a legacy Horreum PostgreSQL database and process through the node graph", generateHelp = true)
public class LoadLegacyRuns implements Command<H5mCommandInvocation> {

    @Inject
    FolderService folderService;

    @Inject
    ValueService valueService;

    @Inject
    ProcessingServiceInterface processingService;

    @Inject
    WorkService workService;

    @Option(name = "username", acceptNameWithoutDashes = true, description = "legacy db username", defaultValue = "quarkus")
    String username;

    @Option(name = "password", acceptNameWithoutDashes = true, description = "legacy db password", defaultValue = "quarkus")
    String password;

    @Option(name = "url", acceptNameWithoutDashes = true, description = "legacy connection url", defaultValue = "jdbc:postgresql://0.0.0.0:")
    String url;

    @Option(name = "testId", acceptNameWithoutDashes = true, description = "specify which test to load. Loads all if unspecified")
    Long testId;

    @Option(name = "limit", acceptNameWithoutDashes = true, description = "max runs to load", defaultValue = "-1")
    int limit;

    @Option(name = "offset", acceptNameWithoutDashes = true, description = "how many runs to skip", defaultValue = "-1")
    int offset;

    @Option(name = "batch", acceptNameWithoutDashes = true, description = "max runs to batch at once", defaultValue = "-1")
    int batch;

    @Option(name = "pause", acceptNameWithoutDashes = true, description = "pause for user input after every batch", hasValue = false, defaultValue = "false")
    boolean pause;

    @Override
    public CommandResult execute(H5mCommandInvocation invocation) throws InterruptedException {
        try {
            return doExecute(invocation);
        } catch (Exception e) {
            invocation.println("Error: " + e.getMessage());
            return CommandResult.FAILURE;
        }
    }

    private CommandResult doExecute(H5mCommandInvocation invocation) throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put(AgroalPropertiesReader.MAX_SIZE, "1");
        props.put(AgroalPropertiesReader.MIN_SIZE, "1");
        props.put(AgroalPropertiesReader.INITIAL_SIZE, "1");
        props.put(AgroalPropertiesReader.MAX_LIFETIME_S, "57");
        props.put(AgroalPropertiesReader.ACQUISITION_TIMEOUT_S, "54");
        props.put(AgroalPropertiesReader.PRINCIPAL, username);
        props.put(AgroalPropertiesReader.CREDENTIAL, password);
        props.put(AgroalPropertiesReader.PROVIDER_CLASS_NAME, "org.postgresql.Driver");
        props.put(AgroalPropertiesReader.JDBC_URL, url);
        AgroalDataSource ds = AgroalDataSource.from(new AgroalPropertiesReader()
                .readProperties(props)
                .get());

        Map<Long, String> tests = new HashMap<>();
        try (Connection connection = ds.getConnection()) {
            if (testId != null && testId > -1) {
                try (PreparedStatement statement = connection.prepareStatement("select name from test where id = ?")) {
                    statement.setLong(1, testId);
                    try (ResultSet rs = statement.executeQuery()) {
                        while (rs.next()) {
                            tests.put(testId, rs.getString("name"));
                        }
                    }
                }
            } else {
                try (Statement statement = connection.createStatement()) {
                    try (ResultSet rs = statement.executeQuery("select id,name from test")) {
                        while (rs.next()) {
                            tests.put(rs.getLong(1), rs.getString(2));
                        }
                    }
                }
            }
            invocation.println("loaded " + tests.size() + " legacy tests");
            for (Long testId : tests.keySet()) {
                String name = tests.get(testId);
                Folder folder = folderService.find(name);
                if (folder == null) {
                    invocation.println("Failed to find Folder for test " + name + " id=" + testId);
                    continue;
                }
                try (PreparedStatement ps = connection.prepareStatement("select count(id) from run where testid = ? and trashed = false")) {
                    ps.setLong(1, testId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long totalRuns = rs.getLong(1);
                            long toLoad = limit > 0 ? Math.min(totalRuns, limit) : totalRuns;
                            invocation.println("loading " + toLoad + " of " + totalRuns + " uploads to " + name);
                        }
                    }
                }
                String runQuery = limit > 0
                        ? "select id,data from run where testid = ? and trashed = false order by id asc limit ?"
                        : "select id,data from run where testid = ? and trashed = false order by id asc";
                if (offset > 0) {
                    runQuery += " offset ?";
                }
                connection.setAutoCommit(false);
                try (PreparedStatement ps = connection.prepareStatement(runQuery)) {
                    ps.setFetchSize(batch > 0 ? Math.max(5, batch) : 5);
                    ps.setLong(1, testId);
                    if (limit > 0) ps.setInt(2, limit);
                    if (offset > 0) {
                        if (limit > 0) {
                            ps.setInt(3, offset);
                        } else {
                            ps.setInt(2, offset);
                        }
                    }
                    int count = 0;
                    int batchCount = 0;
                    int completedSinceReport = 0;
                    long windowStart = System.currentTimeMillis();
                    Deque<Long> inFlight = new ArrayDeque<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (Thread.interrupted()) throw new InterruptedException("Import interrupted");
                            Long id = rs.getLong(1);
                            invocation.println(name + " " + id);
                            // Parse into a flat JqDocument tape and wrap lazily — avoids
                            // eager per-node Java object allocation for untouched subtrees
                            // and enables direct tape-to-bytes serialization on persist.
                            byte[] bytes = rs.getBytes("data");
                            JqValue data = JqValues.parseDocument(bytes).toLazyJqValue();
                            if (batch > 0 && !pause && inFlight.size() >= batch) {
                                // Sliding-window pipelining: fetch and parse the next run
                                // on this thread while workers process the in-flight window,
                                // then wait only for the oldest upload before submitting it.
                                processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                                completedSinceReport++;
                                if (completedSinceReport >= batch) {
                                    long now = System.currentTimeMillis();
                                    invocation.println(String.format("batch complete in %.1fs", (now - windowStart) / 1000.0));
                                    windowStart = now;
                                    completedSinceReport = 0;
                                }
                            }
                            inFlight.addLast(valueService.createRootValue(folder.id(), data));
                            count++;
                            batchCount++;
                            if (batch > 0 && pause && batchCount >= batch) {
                                long batchStart = System.currentTimeMillis();
                                invocation.println("waiting for batch of " + batchCount + " to complete");
                                while (!inFlight.isEmpty()) {
                                    processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                                }
                                invocation.println(String.format("batch complete in %.1fs", (System.currentTimeMillis() - batchStart) / 1000.0));
                                invocation.getShell().readLine(new Prompt("Press Enter to continue..."));
                                batchCount = 0;
                            }
                        }
                    }
                    // Wait for any remaining uploads
                    if (!inFlight.isEmpty()) {
                        long finalStart = System.currentTimeMillis();
                        invocation.println("waiting for final " + inFlight.size() + " uploads to complete");
                        while (!inFlight.isEmpty()) {
                            processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                            completedSinceReport++;
                            if (batch > 0 && !pause && completedSinceReport >= batch) {
                                long now = System.currentTimeMillis();
                                invocation.println(String.format("batch complete in %.1fs", (now - windowStart) / 1000.0));
                                windowStart = now;
                                completedSinceReport = 0;
                            }
                        }
                        invocation.println(String.format("final batch complete in %.1fs", (System.currentTimeMillis() - finalStart) / 1000.0));
                    }
                    invocation.println("loaded " + count + " runs");
                } finally {
                    connection.setAutoCommit(true);
                }
            }
        } finally {
            ds.close();
        }
        return CommandResult.SUCCESS;
    }
}
