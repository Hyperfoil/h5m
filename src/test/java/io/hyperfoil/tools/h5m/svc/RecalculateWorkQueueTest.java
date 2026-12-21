package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.h5m.api.EphemeralMode;
import io.hyperfoil.tools.h5m.api.Value;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.ValueEntity;
import io.hyperfoil.tools.h5m.entity.node.JqNode;
import io.hyperfoil.tools.h5m.entity.work.Work;
import io.hyperfoil.tools.h5m.queue.WorkQueue;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.*;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(WorkServiceTest.NoWorkers.class)
public class RecalculateWorkQueueTest {

    @Inject
    TransactionManager tm;

    @Inject
    WorkService workService;

    @Inject
    FolderService folderService;
    @Inject
    NodeService nodeService;
    @Inject
    ValueService valueService;
    @Inject
    ProcessingService processingService;

    @Inject
    EntityManager em;

    private String printQueue(){
        return workService.getQueue().stream().toList().stream().map(Object::toString).collect(Collectors.joining("\n"));
    }

    @Test
    public void recalculateNode_before_first_upload_node() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.persist();
        NodeEntity b = new JqNode("b",".",a);
        b.group=folder.group;
        b.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
                """
                { "a" : 1  }
                """
        ));
        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload\n"+printQueue());

        tm.begin();
        NodeEntity found = nodeService.read(a.id);
        found.operation = ".a + 1";
        found.persist();
        tm.commit();

        processingService.recalculateNode(found.id);
        ProcessingService.ActivityTracker aTracker = processingService.getByNodeId(found.id);

        //TODO should aTracker be done because it doesn't queue any work or should it be one when upload is done?
        assertFalse(aTracker.getFuture().isDone());
        assertFalse(aTracker.getFuture().isCancelled());
        assertFalse(processingService.getByRootValueId(uploadId).getFuture().isDone());
        assertFalse(processingService.getByRootValueId(uploadId).getFuture().isCancelled());

        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload\n"+printQueue());

        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        if(todo instanceof Work w){
            assertTrue(w.isDispatch(),"work should be dispatch due to upload");
        }else{
            fail("runnable should be instance of Work");
        }

        workService.execute((Work)todo);

        assertFalse(aTracker.getFuture().isDone());
        assertFalse(aTracker.getFuture().isCancelled());
        assertFalse(processingService.getByRootValueId(uploadId).getFuture().isDone());
        assertFalse(processingService.getByRootValueId(uploadId).getFuture().isCancelled());

        assertEquals(1,workService.getQueue().size(),"b should be queued by a\n"+printQueue());
        //check the value before it is removed by ephemeral
        List<Value> aValues = valueService.getNodeValues(a.id);
        assertEquals(1,aValues.size(),"a create 1 value:"+aValues);
        Value aValue = aValues.getFirst();
        assertNotNull(aValue);
        assertEquals(JqValues.parse("2"),aValue.data(),"value should reflect change to node that occurred while queued");


        todo = workService.getQueue().poll();
        assertNotNull(todo);
        if(todo instanceof Work w){
            assertTrue(w.isDispatch(),"work should be dispatch due to upload");
        }else{
            fail("runnable should be instance of Work");
        }
        workService.execute((Work)todo);
        assertEquals(0,workService.getQueue().size(),"the queue should be empty");

        assertTrue(aTracker.getFuture().isDone());
        assertFalse(aTracker.getFuture().isCancelled());
        // upload tracker is removed from the map on completion
        assertNull(processingService.getByRootValueId(uploadId), "upload should be complete");


        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        Value bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("2"),bValue.data(),"value should reflect change to node that occurred while queued");

    }

    @Test
    //@Disabled("java.lang.IllegalStateException: Cannot recalculate while 1 upload(s) are in progress for folder recalculate_during_upload_uses_new_operation")
    public void recalculateNode_pending_node_during_upload() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.ephemeral=EphemeralMode.KEEP;
        a.persist();
        NodeEntity b = new JqNode("b",".",a);
        b.group=folder.group;
        b.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
            """
            { "a" : 1  }
            """
        ));
        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload");
        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);

        assertEquals(1,workService.getQueue().size(),"b should be queued by a");

        tm.begin();
        NodeEntity found = nodeService.read(b.id);
        found.operation = ". + 1";
        found.persist();
        tm.commit();

        processingService.recalculateNode(found.id);
        ProcessingService.ActivityTracker bTracker = processingService.getByNodeId(found.id);
        //the changed node is already in the work queue and should not cause a new work to be queued
        assertEquals(1,workService.getQueue().size());
        todo = workService.getQueue().poll();
        assertNotNull(todo);
        if(todo instanceof Work w){
            assertTrue(w.isDispatch(),"work should be dispatch because of upload");
        }else{
            fail("the runnable should be an instance of Work");
        }
        workService.execute((Work)todo);
        assertEquals(0,workService.getQueue().size(),"the queue should be empty\n"+printQueue());

        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        Value bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("2"),bValue.data(),"value should reflect change to node that occurred while queued");
    }
    @Test
    //@Disabled("java.lang.IllegalStateException: Cannot recalculate while 1 upload(s) are in progress for folder recalculate_during_upload_uses_new_operation")
    public void recalculateNode_active_node_during_upload() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.ephemeral= EphemeralMode.KEEP;
        a.persist();
        NodeEntity b = new JqNode("b",".",a);
        b.group=folder.group;
        b.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
                """
                { "a" : 1  }
                """
        ));
        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload");
        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);

        assertEquals(1,workService.getQueue().size(),"b should be queued by a");

        todo = workService.getQueue().poll();
        assertEquals(0,workService.getQueue().size(),"the queue should be empty");
        assertNotNull(todo);

        assertEquals(0,workService.getQueue().size());

        tm.begin();
        NodeEntity found = nodeService.read(b.id);
        found.operation = ". + 1";
        found.persist();
        tm.commit();

        processingService.recalculateNode(found.id);

        assertEquals(0,workService.getQueue().size());
        //the changed node is already in the work queue and should not cause a new work to be queued
        if(todo instanceof Work w){
            assertTrue(w.isDispatch(),"work should be dispatch because of upload");
        }else{
            fail("the runnable should be an instance of Work");
        }
        workService.execute((Work)todo);
        assertEquals(0,workService.getQueue().size(),"the queue should be empty");

        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        Value bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("2"),bValue.data(),"value should reflect change to node that occurred while queued");
    }

    @Test
    //@Disabled("java.lang.IllegalStateException: Cannot recalculate while 1 upload(s) are in progress for folder recalculate_during_upload_uses_new_operation")
    public void recalculateNode_ancestor_of_active_upload_node() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.persist();
        NodeEntity b = new JqNode("b",".",a);
        b.group=folder.group;
        b.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
                """
                { "a" : 1  }
                """
        ));
        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload");
        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);
        assertEquals(1,workService.getQueue().size(),"b should be queued by a");
        todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        assertEquals(0,workService.getQueue().size(),"queue should be empty");

        tm.begin();
        NodeEntity found = nodeService.read(a.id);
        found.operation = ".a + 1";
        found.persist();
        tm.commit();

        processingService.recalculateNode(found.id);
        assertEquals(1,workService.getQueue().size(),"a should be queued");
        Runnable pending =  workService.getQueue().peek();
        assertNotNull(pending);
        if(pending instanceof Work w){
            assertNotNull(w.getActiveNodes());
            assertTrue(w.getActiveNodes().stream().anyMatch(n->n.name.equals(a.name)),"a should be pending");
        }else{
            fail("pending runnable should have been an instance of Work");
        }

        workService.execute((Work)todo);
        assertEquals(1,workService.getQueue().size(),"finishing b should not queue more work");

        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        Value bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("1"),bValue.data(),"value should use previous value from a");

        todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);
        assertEquals(1,workService.getQueue().size(),"b should be queued by a");

        todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);
        assertEquals(0,workService.getQueue().size(),"queue should be empty");


        bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("2"),bValue.data(),"value should reflect change to node that occurred while queued");

    }

    @Test
    public void recalculateNode_ancestor_of_pending_recalculate_node() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.persist();
        NodeEntity b = new JqNode("b",".",a);
        b.group=folder.group;
        b.persist();
        tm.commit();

        assertTrue(nodeService.isEphemeral(a),"a should be ephemeral");

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
                """
                { "a" : 1  }
                """
        ));
        assertEquals(1,workService.getQueue().size(),"only a should be queued by upload");
        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);
        assertEquals(1,workService.getQueue().size(),"b should be queued by a");
        todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);
        assertEquals(0,workService.getQueue().size(),"queue should be empty");

        tm.begin();
        NodeEntity found = nodeService.read(b.id);
        found.operation = ". + 1";
        found.persist();
        tm.commit();

        assertNull(processingService.getByRootValueId(uploadId), "upload should be complete");

        processingService.recalculateNode(found.id);
        ProcessingService.ActivityTracker bTracker = processingService.getByNodeId(found.id);

        assertEquals(2,workService.getQueue().size(),"queue should have a and b because a is ephemeral:\n"+printQueue());
        todo = workService.getQueue().poll();
        assertNotNull(todo);
        if(todo instanceof Work w){
            assertFalse(w.isCascade(),"a should not cascade");
        }else{
            fail("runnable should be a work instance");
        }
        workService.execute((Work)todo);
        assertEquals(1,workService.getQueue().size(),"b should be queued");

        tm.begin();
        found = nodeService.read(a.id);
        found.operation = ".a + 1";
        found.persist();
        tm.commit();

        processingService.recalculateNode(found.id);
        ProcessingService.ActivityTracker aTracker = processingService.getByNodeId(found.id);

        assertFalse(bTracker.getFuture().isDone());
        assertFalse(bTracker.getFuture().isCancelled());

        assertEquals(2,workService.getQueue().size(),"queue should have a and b:\n"+printQueue());

        todo = workService.getQueue().poll();
        if(todo instanceof Work w){
            assertNotNull(w.getActiveNodes());
            assertTrue(w.getActiveNodes().stream().anyMatch(n->n.name.equals(a.name)),"a should be selected: "+w.getActiveNodes());
        }else{
            fail("pending runnable should have been an instance of Work");
        }
        workService.execute((Work)todo);

        List<Value> aValues = valueService.getNodeValues(a.id);
        assertEquals(1,aValues.size(),"a create 1 value:"+aValues);
        Value aValue = aValues.getFirst();
        assertNotNull(aValue);
        assertEquals(JqValues.parse("2"),aValue.data(),"value should reflect change to node that occurred while queued");

        assertEquals(1,workService.getQueue().size(),"b should be queued\n"+printQueue());

        assertFalse(aTracker.getFuture().isDone());
        assertFalse(bTracker.getFuture().isDone());

        todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class, todo);
        workService.execute((Work)todo);

        assertEquals(0,workService.getQueue().size(),"queue should be empty");

        assertTrue(aTracker.getFuture().isDone());
        assertTrue(bTracker.getFuture().isDone());


        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1,bValues.size(),"b create 1 value:"+bValues);
        Value bValue = bValues.getFirst();
        assertNotNull(bValue);
        assertEquals(JqValues.parse("3"),bValue.data(),"value should reflect change to node that occurred while queued");
    }

    @Test
    public void recalculateNode_changing_sources_changes_work_order() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        assertNotNull(folder);

        NodeEntity a = new JqNode("a",".a",folder.group.root);
        a.group=folder.group;
        a.persist();
        NodeEntity aa = new JqNode("aa",".",a);
        aa.group=folder.group;
        aa.persist();
        NodeEntity aaa = new JqNode("aaa",".+.",a);
        aaa.group=folder.group;
        aaa.persist();
        NodeEntity t = new JqNode("t","add",a);
        t.group=folder.group;
        t.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId,JqValues.parse(
                """
                { "a" : 1 }
                """
        ));
        Runnable todo = workService.getQueue().poll();
        assertNotNull(todo);
        assertInstanceOf(Work.class,todo);
        workService.execute((Work)todo);
        //should put t in the work queue
        //change t to reference aaa and a
        tm.begin();
        a = nodeService.read(a.id);
        aa = nodeService.read(aa.id);
        aaa = nodeService.read(aaa.id);
        NodeEntity found = nodeService.read(t.id);
        found.sources=List.of(a,aa,aaa);
        found.persist();
        tm.commit();
        //
        assertFalse(processingService.getByRootValueId(uploadId).getFuture().isDone(),"upload should be active");
        processingService.recalculateNode(found.id);
        ProcessingService.ActivityTracker tTracker = processingService.getByNodeId(found.id);
        //should add aaa ahead of t in queue

        //using a loop because right now work for t is duplicating
        while(!workService.getQueue().isEmpty()){
            todo = workService.getQueue().poll();
            assertNotNull(todo);
            if(todo instanceof Work w){
                workService.execute(w);
            }else{
                fail("runnable should be a work instance");
            }
        }

        List<Value> values = valueService.getNodeValues(t.id);
        assertNotNull(values);
        assertEquals(1,values.size(),"only one value for t");
        Value value = values.getFirst();
        assertNotNull(value);
        assertEquals(JqValues.parse("4"),value.data());
    }

    @Test
    public void inFlightUploadSkipsEphemeralDbWriteAndServesDescendantsWithoutSql() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        NodeEntity a = new JqNode("a", ".a", folder.group.root);
        a.group = folder.group;
        a.persist();
        NodeEntity b = new JqNode("b", ". + 10", a);
        b.group = folder.group;
        b.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(folderId, JqValues.parse("{\"a\": 7}"));
        assertNotNull(valueService.getInFlightUpload(uploadId), "UploadContext should be registered");

        // Execute intermediate ephemeral node a
        Runnable todo = workService.getQueue().poll();
        assertInstanceOf(Work.class, todo);
        workService.execute((Work) todo);

        // 1) Raw DB row for ephemeral node a must already have data = NULL (never serialized to DB)
        tm.begin();
        List<?> rawData = em.createNativeQuery("SELECT data FROM value WHERE node_id = :nodeId")
                .setParameter("nodeId", a.id)
                .getResultList();
        assertEquals(1, rawData.size());
        assertNull(rawData.getFirst(), "Ephemeral intermediate value.data must be NULL in DB even mid-upload");
        tm.commit();

        // 2) Mid-upload read API still sees ephemeral data from in-memory store
        List<Value> midValues = valueService.getNodeValues(a.id);
        assertEquals(1, midValues.size());
        assertEquals(JqValues.parse("7"), midValues.getFirst().data());
        assertEquals(JqValues.parse("7"), valueService.getValueData(midValues.getFirst().id()));

        // 3) Descendant lookups against the active upload execute ZERO SQL queries
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            tm.begin();
            ValueEntity detachedRoot = valueService.createDetachedRootEntity(valueService.getInFlightUpload(uploadId));
            NodeEntity managedA = em.find(NodeEntity.class, a.id);
            NodeEntity managedB = em.find(NodeEntity.class, b.id);
            stats.clear();

            Map<Long, List<ValueEntity>> byNodes = valueService.getDescendantValuesByNodes(detachedRoot, List.of(managedA));
            assertEquals(1, byNodes.get(a.id).size());
            assertEquals(JqValues.parse("7"), byNodes.get(a.id).getFirst().data);

            Map<String, ValueEntity> byPathB = valueService.getDescendantValueByPath(detachedRoot, managedB);
            assertTrue(byPathB.isEmpty(), "Uncomputed node b must short-circuit to empty map");

            assertTrue(valueService.hasDescendantValue(List.of(detachedRoot), managedA));
            assertFalse(valueService.hasDescendantValue(List.of(detachedRoot), managedB));

            Map<Long, Map<Long, List<ValueEntity>>> batchDesc =
                    valueService.getDescendantsByParentAndNodes(List.of(detachedRoot), List.of(managedA));
            assertEquals(1, batchDesc.get(uploadId).get(a.id).size());
            assertEquals(JqValues.parse("7"), batchDesc.get(uploadId).get(a.id).getFirst().data);

            assertEquals(0, stats.getPrepareStatementCount(),
                    "In-flight upload descendant lookups must execute zero SQL statements");
            tm.commit();
        } finally {
            stats.setStatisticsEnabled(prevStats);
        }

        // 4) Execute leaf node b: computes from a's in-memory ephemeral data and completes upload
        todo = workService.getQueue().poll();
        assertInstanceOf(Work.class, todo);
        workService.execute((Work) todo);
        assertEquals(0, workService.getQueue().size());

        // 5) After completion, UploadContext and ephemeral data are cleared while leaf b is persisted
        assertNull(valueService.getInFlightUpload(uploadId), "UploadContext must be cleared on completion");
        assertNull(valueService.getNodeValues(a.id).getFirst().data(), "Ephemeral a.data must be null after completion");
        List<Value> bValues = valueService.getNodeValues(b.id);
        assertEquals(1, bValues.size());
        assertEquals(JqValues.parse("17"), bValues.getFirst().data());
    }

    @Test
    public void rdSeriesCacheServesSubsequentUploadsWithoutSqlAndInvalidatesOnMutation() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        NodeEntity dataset = new JqNode("dataset", ".ds", folder.group.root);
        dataset.group = folder.group;
        dataset.persist();
        NodeEntity rangeNode = new JqNode("metric", ".metric", dataset);
        rangeNode.group = folder.group;
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("ts", ".ts", dataset);
        domainNode.group = folder.group;
        domainNode.persist();
        NodeEntity envNode = new JqNode("env", ".env", dataset);
        envNode.group = folder.group;
        envNode.persist();
        io.hyperfoil.tools.h5m.entity.node.FingerprintNode fpNode =
                new io.hyperfoil.tools.h5m.entity.node.FingerprintNode("fp", "", List.of(envNode));
        fpNode.group = folder.group;
        fpNode.persist();
        io.hyperfoil.tools.h5m.entity.node.RelativeDifference rdNode =
                new io.hyperfoil.tools.h5m.entity.node.RelativeDifference("rd", "");
        rdNode.group = folder.group;
        rdNode.setWindow(2);
        rdNode.setMinPrevious(2);
        rdNode.setThreshold(0.2);
        rdNode.setNodes(fpNode, dataset, rangeNode, domainNode);
        rdNode.persist();
        tm.commit();

        Runnable drainQueue = () -> {
            while (!workService.getQueue().isEmpty()) {
                Runnable todo = workService.getQueue().poll();
                assertInstanceOf(Work.class, todo);
                workService.execute((Work) todo);
            }
        };

        // Upload 1: cold miss populates the RD series cache with ts=100
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":100,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();

        // Uploads 2, 3, and out-of-order upload 4 (ts=150) update the series cache incrementally on commit
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":200,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":300,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":150,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();

        // Verify cached lookup inside a Work scope executes ZERO SQL and returns all 4 domains in ascending order
        JqValue fpProd = JqValues.parse("{\"" + envNode.id + "\":\"prod\"}");
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            tm.begin();
            try {
                stats.clear();
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> cached =
                            valueService.getRangeValueForDistinctDomainValuesCached(
                                    rangeNode.id, domainNode.id, JqNumber.of(300),
                                    fpNode.id, fpProd, dataset.id, 10, 10);
                    assertEquals(
                            List.of(JqNumber.of(100), JqNumber.of(150), JqNumber.of(200), JqNumber.of(300)),
                            new ArrayList<>(cached.keys()),
                            "Cached series must reflect incremental + out-of-order commits in ascending domain order");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Warm RD series cache hit must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) {
                    tm.rollback();
                }
                throw t;
            }
        } finally {
            stats.setStatisticsEnabled(prevStats);
        }

        // Upload 5: huge regression spike (metric=500 at ts=400) must trigger RD detection via the warm series cache
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":400,\"metric\":500,\"env\":\"prod\"}}"));
        drainQueue.run();
        List<Value> detections = valueService.getNodeValues(rdNode.id);
        assertFalse(detections.isEmpty(), "Spike at ts=400 should trigger a RelativeDifference detection");

        // Invalidation check 1: deleting a range value must invalidate the cached series
        List<Value> rangeValues = valueService.getNodeValues(rangeNode.id);
        Value ts100Range = rangeValues.stream()
                .filter(v -> v.data() != null && v.data().longValue() == 500L)
                .findFirst().orElseThrow();
        tm.begin();
        valueService.delete(valueService.byId(ts100Range.id()));
        tm.commit();

        tm.begin();
        valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
        try {
            io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> afterDelete =
                    valueService.getRangeValueForDistinctDomainValuesCached(
                            rangeNode.id, domainNode.id, JqNumber.of(400),
                            fpNode.id, fpProd, dataset.id, 10, 10);
            assertEquals(
                    List.of(JqNumber.of(100), JqNumber.of(150), JqNumber.of(200), JqNumber.of(300)),
                    new ArrayList<>(afterDelete.keys()),
                    "Deleting a range value must evict stale entry from RD series cache");
        } finally {
            valueService.endWorkSeriesScope();
        }
        tm.commit();

        // Invalidation check 2: recalculating rangeNode updates values and invalidates the series cache
        tm.begin();
        NodeEntity managedRange = nodeService.read(rangeNode.id);
        managedRange.operation = ".metric * 2";
        managedRange.persist();
        tm.commit();

        processingService.recalculateNode(rangeNode.id);
        drainQueue.run();

        tm.begin();
        valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
        try {
            io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> afterRecalc =
                    valueService.getRangeValueForDistinctDomainValuesCached(
                            rangeNode.id, domainNode.id, JqNumber.of(400),
                            fpNode.id, fpProd, dataset.id, 10, 10);
            assertEquals(20L, afterRecalc.get(JqNumber.of(100)).getFirst().rangeValue().longValue(),
                    "Recalculated range value (10 * 2 = 20) must be reflected after cache invalidation");
            assertEquals(1000L, afterRecalc.get(JqNumber.of(400)).getFirst().rangeValue().longValue(),
                    "Recalculated range value (500 * 2 = 1000) must be reflected after cache invalidation");
        } finally {
            valueService.endWorkSeriesScope();
        }
        tm.commit();
    }

    @Test
    public void workerWaveBatchingCoalescesIndependentSiblingsRespectsDependenciesAndUsesUploadNodeGraph() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        NodeEntity ds = new JqNode("ds", ".ds", folder.group.root);
        ds.group = folder.group;
        ds.persist();

        // 4 independent sibling nodes under ds, plus childOfA depending on a,
        // plus combined depending on all 4 siblings (tests cascade dedup across batch).
        NodeEntity a = new JqNode("a", ".a", ds);
        a.group = folder.group;
        a.persist();
        NodeEntity b = new JqNode("b", ".b", ds);
        b.group = folder.group;
        b.persist();
        NodeEntity c = new JqNode("c", ".c", ds);
        c.group = folder.group;
        c.persist();
        NodeEntity d = new JqNode("d", ".d", ds);
        d.group = folder.group;
        d.persist();

        NodeEntity childOfA = new JqNode("childOfA", ". * 10", a);
        childOfA.group = folder.group;
        childOfA.persist();

        io.hyperfoil.tools.h5m.entity.node.FingerprintNode combined =
                new io.hyperfoil.tools.h5m.entity.node.FingerprintNode("combined", "", List.of(a, b, c, d));
        combined.group = folder.group;
        combined.persist();
        tm.commit();

        long uploadId = valueService.createRootValue(
                folderId, JqValues.parse("{\"ds\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4}}"));
        ValueService.UploadContext ctx = valueService.getInFlightUpload(uploadId);
        assertNotNull(ctx);
        assertNotNull(ctx.nodeGraph, "UploadNodeGraph snapshot should be attached to UploadContext");
        assertTrue(valueService.canSkipEphemeralNullification(uploadId),
                "Unmodified active upload should be eligible to skip redundant nullifyEphemeralData");

        // Step 1: Execute ds — cascades all 4 independent siblings {a, b, c, d}
        Runnable todo = workService.getQueue().poll();
        assertInstanceOf(Work.class, todo);
        workService.execute((Work) todo);
        assertEquals(4, workService.getQueue().size(), "ds should enqueue 4 sibling Work items");

        // Step 2: Worker executes ONE executeFromWorker() call — must coalesce all 4 siblings into ONE transaction
        Runnable firstSibling = workService.getQueue().poll();
        assertInstanceOf(Work.class, firstSibling);
        workService.executeFromWorker((Work) firstSibling);

        // All 4 siblings produced values in one batch, and only 2 deduplicated downstream works
        // (childOfA + combined — NOT 4 duplicate combined works) should be queued.
        assertEquals(2, workService.getQueue().size(),
                "Batched siblings should produce exactly childOfA + 1 deduplicated combined Work");
        assertEquals(1, valueService.getNodeValues(a.id).size());
        assertEquals(1, valueService.getNodeValues(b.id).size());
        assertEquals(1, valueService.getNodeValues(c.id).size());
        assertEquals(1, valueService.getNodeValues(d.id).size());

        // Step 3: Verify UploadNodeGraph invalidates when nodeService.update() runs
        tm.begin();
        NodeEntity managedChild = nodeService.read(childOfA.id);
        managedChild.operation = ". * 100";
        nodeService.update(managedChild);
        tm.commit();
        assertNull(ctx.nodeGraph, "Node update must invalidate in-flight UploadNodeGraph snapshots");
        assertFalse(valueService.canSkipEphemeralNullification(uploadId),
                "Mid-upload node update must force completeIngestion to run nullifyEphemeralData");

        // Step 4: Drain remaining wave via executeFromWorker() — upload completes cleanly with exact tracker balance
        while (!workService.getQueue().isEmpty()) {
            Runnable next = workService.getQueue().poll();
            assertInstanceOf(Work.class, next);
            workService.executeFromWorker((Work) next);
        }
        assertNull(processingService.getByRootValueId(uploadId), "Upload tracker must complete cleanly after batched waves");
        assertNull(valueService.getInFlightUpload(uploadId), "UploadContext must be cleared on completion");
        assertEquals(JqNumber.of(100), valueService.getNodeValues(childOfA.id).getFirst().data());
        assertEquals(1, valueService.getNodeValues(combined.id).size());
    }

    @Test
    public void hasAnyValueForNodeCacheServesZeroSqlUpdatesOnCommitAndInvalidatesOnDelete() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);

        NodeEntity leaf = new JqNode("leaf", ".v", folder.group.root);
        leaf.group = folder.group;
        leaf.persist();
        tm.commit();

        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            // 1) Cold miss caches false; second call inside Work scope uses 0 SQL
            tm.begin();
            try {
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    assertFalse(valueService.hasAnyValueForNode(leaf.id), "No values yet");
                    stats.clear();
                    assertFalse(valueService.hasAnyValueForNode(leaf.id), "Cached false");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Cached hasAnyValueForNode(false) must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }

            // 2) Upload commits a value for leaf -> cache updates to true post-commit (0 SQL on next check)
            valueService.createRootValue(folderId, JqValues.parse("{\"v\": 42}"));
            while (!workService.getQueue().isEmpty()) {
                Runnable todo = workService.getQueue().poll();
                assertInstanceOf(Work.class, todo);
                workService.execute((Work) todo);
            }

            tm.begin();
            try {
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    stats.clear();
                    assertTrue(valueService.hasAnyValueForNode(leaf.id),
                            "Post-commit write-through must flip cached hasAnyValueForNode to true");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Cached hasAnyValueForNode(true) must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }

            // 3) Deleting the value invalidates cache so next check reloads false from DB
            List<Value> vals = valueService.getNodeValues(leaf.id);
            assertEquals(1, vals.size());
            tm.begin();
            valueService.delete(valueService.byId(vals.getFirst().id()));
            tm.commit();

            tm.begin();
            try {
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    assertFalse(valueService.hasAnyValueForNode(leaf.id),
                            "Deleting last value must invalidate hasAnyValueForNode cache");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }
        } finally {
            stats.setStatisticsEnabled(prevStats);
        }
    }
}
