package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.h5m.api.EphemeralMode;
import io.hyperfoil.tools.h5m.api.Node;
import io.hyperfoil.tools.h5m.api.NodeType;
import io.hyperfoil.tools.h5m.api.Value;
import io.hyperfoil.tools.h5m.api.View;
import io.hyperfoil.tools.h5m.api.ViewComponent;
import io.agroal.api.AgroalDataSource;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.UploadPayloadEntity;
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
    ViewService viewService;

    @Inject
    AgroalDataSource dataSource;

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

    @Test
    public void folderUploadMetadataCacheEliminatesSelectsAndInvalidatesOnMutations() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);
        long groupId = folder.group.id;

        NodeEntity a = new JqNode("a", ".a", folder.group.root);
        a.group = folder.group;
        a.persist();
        NodeEntity b = new JqNode("b", ". + 10", a);
        b.group = folder.group;
        b.persist();
        tm.commit();

        Runnable drainQueue = () -> {
            while (!workService.getQueue().isEmpty()) {
                Runnable todo = workService.getQueue().poll();
                assertInstanceOf(Work.class, todo);
                workService.execute((Work) todo);
            }
        };

        assertFalse(valueService.isFolderUploadMetadataCached(folderId), "Cache should start empty for new folder");

        // 1) First upload populates folder metadata cache
        long upload1 = valueService.createRootValue(folderId, JqValues.parse("{\"a\": 1, \"c\": 10}"));
        assertTrue(valueService.isFolderUploadMetadataCached(folderId), "First upload must populate folder metadata cache");
        ValueService.UploadContext ctx1 = valueService.getInFlightUpload(upload1);
        assertNotNull(ctx1);
        ValueService.UploadNodeGraph graph1 = ctx1.nodeGraph;
        assertNotNull(graph1);
        drainQueue.run();

        assertEquals(List.of(11L), valueService.getNodeValues(b.id).stream()
                .map(v -> v.data().longValue()).toList());

        // 2) Second upload hits cache: 0 HQL/native SELECT queries, 0 entity loads, reuses UploadNodeGraph
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            long upload2 = valueService.createRootValue(folderId, JqValues.parse("{\"a\": 2, \"c\": 20}"));
            assertEquals(0, stats.getQueryExecutionCount(),
                    "Cached createRootValue must execute zero SELECT queries");
            assertEquals(0, stats.getEntityLoadCount(),
                    "Cached createRootValue must execute zero entity loads");
            ValueService.UploadContext ctx2 = valueService.getInFlightUpload(upload2);
            assertNotNull(ctx2);
            assertSame(graph1, ctx2.nodeGraph,
                    "Cached upload should reuse the cached UploadNodeGraph (keeping allowedNodeCache warm)");
        } finally {
            stats.setStatisticsEnabled(prevStats);
        }
        drainQueue.run();
        assertEquals(2, valueService.getNodeValues(b.id).size());

        // Verify intermediate AUTO node a was persisted with data = NULL
        tm.begin();
        try {
            Number nonNullA = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE node_id = :nid AND data IS NOT NULL")
                    .setParameter("nid", a.id)
                    .getSingleResult();
            assertEquals(0L, nonNullA.longValue(), "AUTO intermediate node a should have NULL data in DB");
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }

        // 3) Adding a new top-level node via NodeService invalidates cache so next upload executes it
        Node cNode = nodeService.create("c", groupId, NodeType.JQ, ".c");
        assertFalse(valueService.isFolderUploadMetadataCached(folderId),
                "Node creation must invalidate folder upload metadata cache");

        valueService.createRootValue(folderId, JqValues.parse("{\"a\": 3, \"c\": 30}"));
        assertTrue(valueService.isFolderUploadMetadataCached(folderId),
                "Upload after invalidation should repopulate folder upload metadata cache");
        drainQueue.run();

        List<Value> cValues = valueService.getNodeValues(cNode.id());
        assertEquals(1, cValues.size(), "Newly added top-level node must run on subsequent upload");
        assertEquals(30L, cValues.getFirst().data().longValue());

        // 4) Adding node a to a view upgrades a.ephemeral AUTO -> KEEP and invalidates cache
        viewService.createView(folderId, new View(null, "keep-a-view", folderId,
                List.of(new ViewComponent(null, a.id, "a", "jq", "a", 1))));
        assertFalse(valueService.isFolderUploadMetadataCached(folderId),
                "View upgrading node ephemeral AUTO -> KEEP must invalidate folder upload metadata cache");

        valueService.createRootValue(folderId, JqValues.parse("{\"a\": 4, \"c\": 40}"));
        drainQueue.run();

        tm.begin();
        try {
            Number nonNullA = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE node_id = :nid AND data IS NOT NULL")
                    .setParameter("nid", a.id)
                    .getSingleResult();
            assertEquals(1L, nonNullA.longValue(),
                    "After AUTO -> KEEP upgrade, subsequent upload must persist node a data");
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }

        // 5) Deleting folder invalidates cache
        folderService.delete(folderId);
        assertFalse(valueService.isFolderUploadMetadataCached(folderId),
                "Folder deletion must invalidate folder upload metadata cache");
    }

    @Test
    public void postgresValueDataColumnUsesLz4ToastCompression() throws Exception {
        try (var conn = dataSource.getConnection()) {
            var meta = conn.getMetaData();
            if (!"PostgreSQL".equalsIgnoreCase(meta.getDatabaseProductName())
                    || meta.getDatabaseMajorVersion() < 14) {
                return;
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT attcompression FROM pg_attribute " +
                         "WHERE attrelid = to_regclass('value') AND attname = 'data' AND NOT attisdropped")) {
                assertTrue(rs.next(), "value.data column must exist in pg_attribute");
                assertEquals("l", rs.getString(1),
                        "PostgresStorageInitializer should configure LZ4 ('l') TOAST compression on value.data");
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT indexname FROM pg_indexes WHERE tablename = 'processing'")) {
                List<String> indexNames = new ArrayList<>();
                while (rs.next()) {
                    indexNames.add(rs.getString(1));
                }
                assertTrue(indexNames.contains("idx_processing_completed_value"),
                        "processing table must have idx_processing_completed_value, found: " + indexNames);
                assertTrue(indexNames.contains("idx_processing_folder_completed"),
                        "processing table must have idx_processing_folder_completed, found: " + indexNames);
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT attstorage FROM pg_attribute " +
                         "WHERE attrelid = to_regclass('upload_payload') AND attname = 'payload' AND NOT attisdropped")) {
                assertTrue(rs.next(), "upload_payload.payload column must exist in pg_attribute");
                assertEquals("e", rs.getString(1),
                        "PostgresStorageInitializer should configure EXTERNAL ('e') storage on upload_payload.payload");
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT attname FROM pg_attribute " +
                         "WHERE attrelid = to_regclass('value') AND attnum > 0 AND NOT attisdropped")) {
                List<String> cols = new ArrayList<>();
                while (rs.next()) {
                    cols.add(rs.getString(1));
                }
                assertTrue(cols.contains("root_id"), "value table must have root_id column, found: " + cols);
                assertFalse(cols.contains("last_updated"), "value table must not have redundant last_updated column, found: " + cols);
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'value'")) {
                Map<String, String> valueIndexes = new java.util.HashMap<>();
                while (rs.next()) {
                    valueIndexes.put(rs.getString(1), rs.getString(2));
                }
                assertTrue(valueIndexes.containsKey("idx_value_node_root"),
                        "value table must have idx_value_node_root, found: " + valueIndexes.keySet());
                assertTrue(valueIndexes.containsKey("idx_value_root_node"),
                        "value table must have idx_value_root_node, found: " + valueIndexes.keySet());
                assertTrue(valueIndexes.containsKey("idx_value_folder_id"),
                        "value table must have idx_value_folder_id, found: " + valueIndexes.keySet());
                assertTrue(valueIndexes.get("idx_value_folder_id").toUpperCase(java.util.Locale.ROOT)
                                .contains("WHERE (FOLDER_ID IS NOT NULL)"),
                        "idx_value_folder_id must be a partial index, def=" + valueIndexes.get("idx_value_folder_id"));
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery(
                         "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'value_edge'")) {
                Map<String, String> edgeIndexes = new java.util.HashMap<>();
                while (rs.next()) {
                    edgeIndexes.put(rs.getString(1), rs.getString(2));
                }
                assertEquals(2, edgeIndexes.size(),
                        "value_edge should have only PK + unique idx_value_edge_parent (2 indexes), found: " + edgeIndexes);
                assertTrue(edgeIndexes.containsKey("idx_value_edge_parent"),
                        "value_edge must have idx_value_edge_parent, found: " + edgeIndexes.keySet());
                assertTrue(edgeIndexes.get("idx_value_edge_parent").toUpperCase(java.util.Locale.ROOT).contains("UNIQUE INDEX"),
                        "idx_value_edge_parent must be unique, def=" + edgeIndexes.get("idx_value_edge_parent"));
            }
        }
    }

    @Test
    public void uploadPayloadStoresZstdCompressedRootAndSupportsReadRecalcStructureAndDelete() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);
        long rootNodeId = folder.group.root.id;
        NodeEntity extract = new JqNode("extract", ".metrics[0].score", folder.group.root);
        extract.group = folder.group;
        extract.persist();
        tm.commit();

        Runnable drainQueue = () -> {
            while (!workService.getQueue().isEmpty()) {
                Runnable todo = workService.getQueue().poll();
                assertInstanceOf(Work.class, todo);
                workService.execute((Work) todo);
            }
        };

        // Build a repetitive >256B JSON payload so Zstd compresses it significantly
        StringBuilder sb = new StringBuilder("{\"metrics\":[");
        for (int i = 0; i < 64; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"metric_").append(i).append("\",\"score\":").append(100 + i)
              .append(",\"status\":\"ok\",\"region\":\"us-east-1\"}");
        }
        sb.append("]}");
        byte[] rawBytes = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        JqValue expectedData = JqValues.parseDocument(rawBytes).toLazyJqValue();
        UploadPayloadCodec.PreparedPayload prepared = UploadPayloadCodec.compress(rawBytes);
        assertEquals(UploadPayloadEntity.CODEC_ZSTD, prepared.codec(), "Payload >= 256B should use Zstd codec");
        assertTrue(prepared.payload().length < rawBytes.length / 2,
                "Repetitive JSON should compress well with Zstd (" + prepared.payload().length + " vs " + rawBytes.length + ")");

        long uploadId = valueService.createRootValue(folderId, expectedData, prepared);
        drainQueue.run();

        // 1) Raw value.data must be NULL for root upload; upload_payload must hold Zstd bytes
        tm.begin();
        try {
            Object rawValueData = em.createNativeQuery("SELECT data FROM value WHERE id = :id")
                    .setParameter("id", uploadId)
                    .getSingleResult();
            assertNull(rawValueData, "Root value.data column should be NULL when stored in upload_payload");

            UploadPayloadEntity stored = UploadPayloadEntity.findById(uploadId);
            assertNotNull(stored, "upload_payload row must exist for root value");
            assertEquals(UploadPayloadEntity.CODEC_ZSTD, stored.codec);
            assertEquals(rawBytes.length, stored.uncompressedSize);
            assertEquals(prepared.payload().length, stored.payload.length);
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }

        // 2) Public read APIs (getValueData, getNodeValues, structure) must transparently decompress
        assertEquals(expectedData, valueService.getValueData(uploadId),
                "getValueData must transparently decompress root upload_payload");
        List<Value> rootValues = valueService.getNodeValues(rootNodeId);
        assertEquals(1, rootValues.size());
        assertEquals(expectedData, rootValues.getFirst().data(),
                "getNodeValues on root node must batch-decompress upload_payload");
        JqValue schema = folderService.structure(folderId);
        assertNotNull(schema.getField("metrics"), "folderService.structure must resolve root upload_payload");

        // 3) Post-ingestion recalculation (no active UploadContext) must hydrate root from upload_payload
        tm.begin();
        NodeEntity managedExtract = nodeService.read(extract.id);
        managedExtract.operation = ".metrics[1].score";
        nodeService.update(managedExtract);
        tm.commit();
        processingService.recalculateNode(extract.id);
        drainQueue.run();
        List<Value> recalculated = valueService.getNodeValues(extract.id);
        assertEquals(1, recalculated.size());
        assertEquals(101L, recalculated.getFirst().data().longValue(),
                "Recalculation must hydrate root ValueEntity from upload_payload");

        // 4) Deleting folder must also delete upload_payload rows (no orphans)
        folderService.delete(folderId);
        tm.begin();
        try {
            assertNull(UploadPayloadEntity.findById(uploadId),
                    "Deleting folder must remove associated upload_payload rows");
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }
    }

    @Test
    public void rdDetectionRangeCacheEliminatesSqlAndHandlesWriteThroughAndCrossUpload() throws Exception {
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
        rdNode.setWindow(1);
        rdNode.setMinPrevious(1);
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

        // Baseline + first regression spike at ts=300 -> triggers first RD detection
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":100,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":200,\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":300,\"metric\":500,\"env\":\"prod\"}}"));
        drainQueue.run();
        assertEquals(1, valueService.getNodeValues(rdNode.id).size(), "Spike at ts=300 should create first detection");

        // Next upload at ts=400 populates RD detection seriesCache on cold miss
        valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":400,\"metric\":500,\"env\":\"prod\"}}"));
        drainQueue.run();

        JqValue fpProd = JqValues.parse("{\"" + envNode.id + "\":\"prod\"}");
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            // 1) Warm cache hit for detection range query executes ZERO SQL — including for
            //    a different fingerprint ("staging") with zero detections (all-fingerprints load).
            JqValue fpStaging = JqValues.parse("{\"" + envNode.id + "\":\"staging\"}");
            tm.begin();
            try {
                stats.clear();
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> cachedDet =
                            valueService.getRangeValueForDistinctDomainValuesCached(
                                    rdNode.id, domainNode.id, JqNumber.of(100), JqNumber.of(400),
                                    fpNode.id, fpProd, dataset.id);
                    assertEquals(List.of(JqNumber.of(300)), new ArrayList<>(cachedDet.keys()),
                            "Warm detection series cache must contain ts=300 detection");
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> stagingDet =
                            valueService.getRangeValueForDistinctDomainValuesCached(
                                    rdNode.id, domainNode.id, JqNumber.of(100), JqNumber.of(400),
                                    fpNode.id, fpStaging, dataset.id);
                    assertTrue(stagingDet.isEmpty(),
                            "Different fingerprint with no detections must return empty from cached detection group");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Warm detection range lookups across fingerprints must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }

            // 2) Second regression at ts=600 (after ts=500 baseline) writes through into seriesCache (0 SQL on next read)
            valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":500,\"metric\":500,\"env\":\"prod\"}}"));
            drainQueue.run();
            valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":600,\"metric\":5000,\"env\":\"prod\"}}"));
            drainQueue.run();
            assertEquals(2, valueService.getNodeValues(rdNode.id).size(), "Second spike at ts=600 should create second detection");

            tm.begin();
            try {
                stats.clear();
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> cachedDet =
                            valueService.getRangeValueForDistinctDomainValuesCached(
                                    rdNode.id, domainNode.id, JqNumber.of(100), JqNumber.of(600),
                                    fpNode.id, fpProd, dataset.id);
                    assertEquals(List.of(JqNumber.of(300), JqNumber.of(600)), new ArrayList<>(cachedDet.keys()),
                            "Post-commit write-through must add ts=600 detection to cached series");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Write-through detection lookup must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }

            // 3) Out-of-order upload at ts=550 (low metric=10) alters window for ts=600 (cross-upload groupValue);
            //    cache must stay consistent with live DB (no stale detection or missing detection).
            valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"ts\":550,\"metric\":10,\"env\":\"prod\"}}"));
            drainQueue.run();

            tm.begin();
            try {
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> cachedAfterOoo =
                            valueService.getRangeValueForDistinctDomainValuesCached(
                                    rdNode.id, domainNode.id, JqNumber.of(100), JqNumber.of(600),
                                    fpNode.id, fpProd, dataset.id);
                    io.hyperfoil.tools.yaup.HashedLists<JqValue, ValueService.GroupRangeValue> sqlAfterOoo =
                            valueService.getRangeValueForDistinctDomainValues(
                                    rdNode.id, domainNode.id, JqNumber.of(100), JqNumber.of(600),
                                    fpNode.id, fpProd, dataset.id);
                    assertEquals(new ArrayList<>(sqlAfterOoo.keys()), new ArrayList<>(cachedAfterOoo.keys()),
                            "Detection series cache must match live SQL after out-of-order cross-upload detection update");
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

    @Test
    public void rootIdDenormalizationAndNoDomainFingerprintCacheEliminateCtes() throws Exception {
        String testName = StackWalker.getInstance()
                .walk(s -> s.skip(0).findFirst())
                .get()
                .getMethodName();
        tm.begin();
        long folderId = folderService.create(testName).id();
        FolderEntity folder = folderService.read(folderId);
        NodeEntity rootNode = folder.group.root;

        NodeEntity dataset = new JqNode("dataset", ".ds", rootNode);
        dataset.group = folder.group;
        dataset.persist();
        NodeEntity rangeNode = new JqNode("metric", ".metric", dataset);
        rangeNode.group = folder.group;
        rangeNode.persist();
        NodeEntity envNode = new JqNode("env", ".env", dataset);
        envNode.group = folder.group;
        envNode.persist();
        io.hyperfoil.tools.h5m.entity.node.FingerprintNode fpNode =
                new io.hyperfoil.tools.h5m.entity.node.FingerprintNode("fp", "", List.of(envNode));
        fpNode.group = folder.group;
        fpNode.persist();

        // No-domain RelativeDifference grouped by dataset (same shape as legacy Horreum test 148)
        io.hyperfoil.tools.h5m.entity.node.RelativeDifference rdDataset =
                new io.hyperfoil.tools.h5m.entity.node.RelativeDifference("rd_dataset", "");
        rdDataset.group = folder.group;
        rdDataset.setWindow(1);
        rdDataset.setMinPrevious(2);
        rdDataset.setThreshold(0.2);
        rdDataset.setNodes(fpNode, dataset, rangeNode, null);
        rdDataset.persist();

        // No-domain RelativeDifference grouped by root
        io.hyperfoil.tools.h5m.entity.node.RelativeDifference rdRoot =
                new io.hyperfoil.tools.h5m.entity.node.RelativeDifference("rd_root", "");
        rdRoot.group = folder.group;
        rdRoot.setWindow(1);
        rdRoot.setMinPrevious(2);
        rdRoot.setThreshold(0.2);
        rdRoot.setNodes(fpNode, rootNode, rangeNode, null);
        rdRoot.persist();
        tm.commit();

        Runnable drainQueue = () -> {
            while (!workService.getQueue().isEmpty()) {
                Runnable todo = workService.getQueue().poll();
                assertInstanceOf(Work.class, todo);
                workService.execute((Work) todo);
            }
        };

        long r1 = valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        long r2 = valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"metric\":10,\"env\":\"prod\"}}"));
        drainQueue.run();
        long r3 = valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"metric\":500,\"env\":\"prod\"}}"));
        drainQueue.run();

        assertEquals(1, valueService.getNodeValues(rdDataset.id).size(),
                "No-domain dataset-grouped RD should detect spike on 3rd upload");
        assertEquals(1, valueService.getNodeValues(rdRoot.id).size(),
                "No-domain root-grouped RD should detect spike on 3rd upload");

        // 1) Verify root_id is NULL on roots and exact upload root ID on all derived rows
        tm.begin();
        try {
            Number nonNullRoots = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE id IN (:ids) AND root_id IS NOT NULL")
                    .setParameter("ids", List.of(r1, r2, r3))
                    .getSingleResult();
            assertEquals(0L, nonNullRoots.longValue(), "Root values must have root_id = NULL");

            Number derivedCount = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE root_id IN (:ids)")
                    .setParameter("ids", List.of(r1, r2, r3))
                    .getSingleResult();
            assertTrue(derivedCount.longValue() >= 14L,
                    "All derived values (dataset, metric, env, fp, rd) must carry root_id, got " + derivedCount);

            List<Long> derivedNodeIds = List.of(dataset.id, rangeNode.id, envNode.id, fpNode.id, rdDataset.id, rdRoot.id);
            Number missingRootId = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE node_id IN (:nodeIds) AND root_id IS NULL")
                    .setParameter("nodeIds", derivedNodeIds)
                    .getSingleResult();
            assertEquals(0L, missingRootId.longValue(), "No derived value in this folder may have NULL root_id");
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }

        // 2) Verify chart alignment & rootIdsForValues fast paths (root_id based, 0 recursive CTEs)
        List<JqValue> aligned = valueService.getAlignedValues(rangeNode.id, folderId, fpNode.id);
        assertEquals(3, aligned.size(), "getAlignedValues must align all 3 uploads via root_id");
        assertEquals(10.0, aligned.get(0).getField("metric").asDouble(0), 0.01);
        assertEquals(10.0, aligned.get(1).getField("metric").asDouble(0), 0.01);
        assertEquals(500.0, aligned.get(2).getField("metric").asDouble(0), 0.01);

        List<Value> rdValues = valueService.getNodeValues(rdDataset.id);
        Map<Long, Long> resolvedRoots = valueService.rootIdsForValues(List.of(rdValues.getFirst().id(), r1));
        assertEquals(r3, resolvedRoots.get(rdValues.getFirst().id()), "rd detection must map to upload r3");
        assertEquals(r1, resolvedRoots.get(r1), "root value must map to itself");

        // 3) Verify no-domain findMatchingFingerprint cache hits (0 SQL) + write-through on upload 4
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        long r4;
        try {
            ValueEntity sampleFp;
            tm.begin();
            try {
                ValueEntity root3 = valueService.byId(r3);
                sampleFp = valueService.getDescendantValues(root3, fpNode).getFirst();
                assertNotNull(sampleFp.data, "Initialize lazy fp data before counting cache-hit SQL");
                List<ValueEntity> rootAnc = valueService.getAncestor(sampleFp, rootNode);
                assertEquals(1, rootAnc.size());
                assertEquals(r3, rootAnc.getFirst().id, "getAncestor(fp, rootNode) must resolve r3 via root_id");

                stats.clear();
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    List<ValueEntity> datasetCached = valueService.findMatchingFingerprint(
                            rangeNode, dataset, sampleFp, null, null, null, 3, 0, true);
                    List<ValueEntity> rootCached = valueService.findMatchingFingerprint(
                            rangeNode, rootNode, sampleFp, null, null, null, 3, 0, true);
                    assertEquals(List.of(10L, 10L, 500L),
                            datasetCached.stream().map(v -> v.data.longValue()).toList());
                    assertEquals(List.of(10L, 10L, 500L),
                            rootCached.stream().map(v -> v.data.longValue()).toList());
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Warm no-domain findMatchingFingerprint cache hits must execute zero SQL statements");
                } finally {
                    valueService.endWorkSeriesScope();
                }
                tm.commit();
            } catch (Throwable t) {
                if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
                throw t;
            }

            // Upload 4 writes through incrementally -> next warm lookup sees 777 with ZERO SQL
            r4 = valueService.createRootValue(folderId, JqValues.parse("{\"ds\":{\"metric\":777,\"env\":\"prod\"}}"));
            drainQueue.run();
            assertTrue(r4 > r3);

            tm.begin();
            try {
                ValueEntity fpEntity = valueService.byId(sampleFp.id);
                assertNotNull(fpEntity.data, "Initialize lazy fp data before counting cache-hit SQL");
                stats.clear();
                valueService.beginWorkSeriesScope(valueService.currentSeriesCommitCounter());
                try {
                    List<ValueEntity> datasetAfter4 = valueService.findMatchingFingerprint(
                            rangeNode, dataset, fpEntity, null, null, null, 3, 0, true);
                    List<ValueEntity> rootAfter4 = valueService.findMatchingFingerprint(
                            rangeNode, rootNode, fpEntity, null, null, null, 3, 0, true);
                    assertEquals(List.of(10L, 500L, 777L),
                            datasetAfter4.stream().map(v -> v.data.longValue()).toList(),
                            "Write-through must immediately expose upload 4 in dataset-grouped no-domain cache");
                    assertEquals(List.of(10L, 500L, 777L),
                            rootAfter4.stream().map(v -> v.data.longValue()).toList(),
                            "Write-through must immediately expose upload 4 in root-grouped no-domain cache");
                    assertEquals(0, stats.getPrepareStatementCount(),
                            "Post-write-through no-domain cache hit must execute zero SQL statements");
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

        // 4) Deleting folder must remove BOTH root rows AND derived rows (folder_id IS NULL) and all edges
        List<Long> allFolderNodeIds = List.of(rootNode.id, dataset.id, rangeNode.id, envNode.id, fpNode.id, rdDataset.id, rdRoot.id);
        List<Long> uploadIds = List.of(r1, r2, r3, r4);
        folderService.delete(folderId);
        tm.begin();
        try {
            Number remainingValues = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value WHERE node_id IN (:nodeIds) OR root_id IN (:uploadIds) OR id IN (:uploadIds)")
                    .setParameter("nodeIds", allFolderNodeIds)
                    .setParameter("uploadIds", uploadIds)
                    .getSingleResult();
            Number remainingEdges = (Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM value_edge WHERE parent_id IN (:uploadIds) OR child_id IN (:uploadIds)")
                    .setParameter("uploadIds", uploadIds)
                    .getSingleResult();
            assertEquals(0L, remainingValues.longValue(),
                    "deleteForFolder must clean up derived rows via root_id as well as folder-owned rows");
            assertEquals(0L, remainingEdges.longValue(),
                    "deleteForFolder must leave zero orphaned value_edge rows");
            tm.commit();
        } catch (Throwable t) {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
            throw t;
        }
    }
}
