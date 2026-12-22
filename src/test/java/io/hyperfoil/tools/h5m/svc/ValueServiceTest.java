package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.jjq.value.*;
import io.hyperfoil.tools.h5m.FreshDb;
import io.hyperfoil.tools.h5m.api.Value;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.NodeGroupEntity;
import io.hyperfoil.tools.h5m.entity.ValueEntity;
import io.hyperfoil.tools.h5m.entity.mapper.ApiMapper;
import io.hyperfoil.tools.h5m.entity.mapper.CycleAvoidingContext;
import io.hyperfoil.tools.h5m.entity.node.FingerprintNode;
import io.hyperfoil.tools.h5m.entity.node.JqNode;
import io.hyperfoil.tools.h5m.entity.node.RelativeDifference;
import io.hyperfoil.tools.h5m.entity.node.RootNode;
import io.hyperfoil.tools.h5m.provided.DatabaseEngine;
import io.hyperfoil.tools.yaup.HashedLists;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.*;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
public class ValueServiceTest extends FreshDb {

    @Inject
    ValueService valueService;

    @Inject
    ApiMapper apiMapper;

    @Inject
    TransactionManager tm;

    @Inject
    EntityManager em;

    @Inject
    FolderService folderService;

    @Inject
    ProcessingService processingService;

    @Inject
    WorkService workService;

    @Inject
    DatabaseEngine db;

    @Test
    public void getRangeValueForDistinctDomainValues_count_missing_domain() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range",".r",rootNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain",".d",rootNode);
        domainNode.persist();
        NodeEntity fingerprintNode = new JqNode("fingerprint",".f",rootNode);
        fingerprintNode.persist();

        List<ValueEntity> roots = new ArrayList<>();

        for(String input : List.of(
                """
                    { "f" : "yay", "d" : 1, "r" : 1}
                """,
                """
                    { "f" : "yay", "r" : 10 }
                """,
                """
                    { "f" : "yay", "d" : 3, "r" : 2}
                """
        )){
            JqValue value = JqValues.parse(input);
            ValueEntity rootValue = new ValueEntity(null,rootNode,value);
            rootValue.persist();
            roots.add(rootValue);
            if(value.has("d")) {
                ValueEntity domainValue = new ValueEntity(null, domainNode, value.getField("d"), List.of(rootValue));
                domainValue.persist();
            }
            if(value.has("r")){
                ValueEntity rangeValue = new ValueEntity(null,rangeNode,value.getField("r"),List.of(rootValue));
                rangeValue.persist();
            }
            ValueEntity fingerprintValue = new ValueEntity(null,fingerprintNode,value.getField("f"),List.of(rootValue));
            fingerprintValue.persist();
        }
        tm.commit();

        HashedLists<JqValue,ValueService.GroupRangeValue> found = valueService.getRangeValueForDistinctDomainValues(rangeNode.id,domainNode.id,JqNumber.of(1),fingerprintNode.id,JqString.of("yay"),rootNode.id,1,2);
        assertNotNull(found);

        assertEquals(2,found.size());
        assertTrue(found.containsKey(JqNumber.of(1)),"found should have entry for domain=1: "+found.keys());
        assertTrue(found.containsKey(JqNumber.of(3)),"found should have entry for domain=3: "+found.keys());

    }

    @Test
    public void getRangeValueForDistinctDomainValues_counts() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        RootNode rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("a",".a[]",rootNode);
        datasetNode.persist();
        NodeEntity fNode = new JqNode("f",".f",datasetNode);
        fNode.persist();
        NodeEntity dNode = new JqNode("d",".d",datasetNode);
        dNode.persist();
        NodeEntity rNode = new JqNode("r",".r",datasetNode);
        rNode.persist();
        NodeEntity cNode = new JqNode("c",".c",datasetNode);
        cNode.persist();

        Map<String,ValueEntity> values = new HashMap<>();
        List<String> roots = List.of(
                """
                { "a": [ { "f" : "yay", "d": "0.0.1-EA1", "r": 10}, { "f" : "nay", "d": "0.0.1-EA1", "r": 20 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.0.1-EA1", "r": 10}, { "f" : "nay", "d": "1.1.1-EA1", "r": 22 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.0", "r": 11} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.0.0", "r": 8,  "c" : 0.5} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.1", "r": 12} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.2", "r": 13} ] }
                """);
        for(int r=0;r<roots.size();r++){
            JqValue data = JqValues.parse(roots.get(r));
            ValueEntity rootValue = new  ValueEntity(null,rootNode,data);
            rootValue.persist();
            values.put(rootNode.name+r,rootValue);
            List<JqValue> datasets = rootValue.data.getField("a").asList();
            for(int i=0; i<datasets.size();i++){
                ValueEntity dataset = new ValueEntity(null,datasetNode,datasets.get(i),List.of(rootValue));
                dataset.persist();
                values.put(datasetNode.name+r+"_"+i,dataset);

                ValueEntity fValue = new ValueEntity(null,fNode,dataset.data.getField("f"),List.of(dataset));
                fValue.persist();
                values.put(fNode.name+r+"_"+i,fValue);
                ValueEntity dValue = new ValueEntity(null,dNode,dataset.data.getField("d"),List.of(dataset));
                dValue.persist();
                values.put(dNode.name+r+"_"+i,dValue);
                ValueEntity rValue = new ValueEntity(null,rNode,dataset.data.getField("r"),List.of(dataset));
                rValue.persist();
                values.put(rNode.name+r+"_"+i,rValue);
                if(dataset.data.has("c")){
                    ValueEntity cValue = new ValueEntity(null,cNode,dataset.data.getField("c"),List.of(dataset));
                    cValue.persist();
                    values.put(cNode.name+r+"_"+i,cValue);
                }
            }
        }
        tm.commit();

        HashedLists<JqValue,ValueService.GroupRangeValue> found = valueService.getRangeValueForDistinctDomainValues(rNode.id,dNode.id,values.get(dNode.name+"2_0").data,fNode.id,values.get(fNode.name+"2_0").data,datasetNode.id,1,2);
        assertNotNull(found);
        assertEquals(4,found.size());
        assertTrue(found.containsKey(JqString.of("0.1.0")),"missing expected key: "+found.keys());
        assertEquals(1,found.get(JqString.of("0.1.0")).size(),"0.1.0 should have 1 entry: "+found.get(JqString.of("0.1.0")));
        assertEquals(JqNumber.of(11),found.get(JqString.of("0.1.0")).getFirst().rangeValue());
        assertTrue(found.containsKey(JqString.of("0.0.1-EA1")),"missing expected key: "+found.keys());
        assertTrue(found.containsKey(JqString.of("0.1.1")),"missing expected key: "+found.keys());
        assertTrue(found.containsKey(JqString.of("0.1.2")),"missing expected key: "+found.keys());
        assertEquals(2,found.get(JqString.of("0.0.1-EA1")).size(),"0.0.1-EA1 should have two entries: "+found.get(JqString.of("0.0.1-EA1")));
    }
    @Test
    public void getRangeValueForDistinctDomainValues_counts_numeric_domain() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        RootNode rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("a",".a[]",rootNode);
        datasetNode.persist();
        NodeEntity fNode = new JqNode("f",".f",datasetNode);
        fNode.persist();
        NodeEntity dNode = new JqNode("d",".d",datasetNode);
        dNode.persist();
        NodeEntity rNode = new JqNode("r",".r",datasetNode);
        rNode.persist();
        NodeEntity cNode = new JqNode("c",".c",datasetNode);
        cNode.persist();


        Map<String,ValueEntity> values = new HashMap<>();
        List<String> roots = List.of(
                """
                { "a": [ { "f" : "yay", "d": 2, "r": 10}, { "f" : "nay", "d": 2, "r": 20 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 2, "r": 10}, { "f" : "nay", "d": 2, "r": 22 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 3, "r": 11} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 1, "r": 8,  "c" : 0.5} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 4, "r": 12} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 5, "r": 13} ] }
                """);
        for(int r=0;r<roots.size();r++){
            JqValue data = JqValues.parse(roots.get(r));
            ValueEntity rootValue = new  ValueEntity(null,rootNode,data);
            rootValue.persist();
            values.put(rootNode.name+r,rootValue);
            List<JqValue> datasets = rootValue.data.getField("a").asList();
            for(int i=0; i<datasets.size();i++){
                ValueEntity dataset = new ValueEntity(null,datasetNode,datasets.get(i),List.of(rootValue));
                dataset.persist();
                values.put(datasetNode.name+r+"_"+i,dataset);

                ValueEntity fValue = new ValueEntity(null,fNode,dataset.data.getField("f"),List.of(dataset));
                fValue.persist();
                values.put(fNode.name+r+"_"+i,fValue);
                ValueEntity dValue = new ValueEntity(null,dNode,dataset.data.getField("d"),List.of(dataset));
                dValue.persist();
                values.put(dNode.name+r+"_"+i,dValue);
                ValueEntity rValue = new ValueEntity(null,rNode,dataset.data.getField("r"),List.of(dataset));
                rValue.persist();
                values.put(rNode.name+r+"_"+i,rValue);
                if(dataset.data.has("c")){
                    ValueEntity cValue = new ValueEntity(null,cNode,dataset.data.getField("c"),List.of(dataset));
                    cValue.persist();
                    values.put(cNode.name+r+"_"+i,cValue);
                }
            }
        }
        tm.commit();

        HashedLists<JqValue,ValueService.GroupRangeValue> found = valueService.getRangeValueForDistinctDomainValues(rNode.id,dNode.id,values.get(dNode.name+"2_0").data,fNode.id,values.get(fNode.name+"2_0").data,datasetNode.id,1,2);
        assertNotNull(found);
        assertEquals(4,found.size(),"unexpected number of entries: "+found);
        assertTrue(found.containsKey(JqNumber.of(3)),"missing expected key: "+found.keys());
        assertEquals(1,found.get(JqNumber.of(3)).size(),"3 should have 1 entry: "+found.get(JqNumber.of(3)));
        assertEquals(JqNumber.of(11),found.get(JqNumber.of(3)).getFirst().rangeValue());
        assertTrue(found.containsKey(JqNumber.of(2)),"missing expected key: "+found.keys());
        assertTrue(found.containsKey(JqNumber.of(4)),"missing expected key: "+found.keys());
        assertTrue(found.containsKey(JqNumber.of(5)),"missing expected key: "+found.keys());
        assertEquals(2,found.get(JqNumber.of(2)).size(),"2 should have two entries: "+found.get(JqNumber.of(2)));
    }

    @Test
    public void getRangeValueForDistinctDomainValues_minMax() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        RootNode rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("a",".a[]",rootNode);
        datasetNode.persist();
        NodeEntity fNode = new JqNode("f",".f",datasetNode);
        fNode.persist();
        NodeEntity dNode = new JqNode("d",".d",datasetNode);
        dNode.persist();
        NodeEntity rNode = new JqNode("r",".r",datasetNode);
        rNode.persist();
        NodeEntity cNode = new JqNode("c",".c",datasetNode);
        cNode.persist();


        Map<String,ValueEntity> values = new HashMap<>();
        List<String> roots = List.of(
                """
                { "a": [ { "f" : "yay", "d": "0.0.1-EA1", "r": 10}, { "f" : "nay", "d": "0.0.1-EA1", "r": 20 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.0.1-EA1", "r": 10}, { "f" : "nay", "d": "1.1.1-EA1", "r": 22 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.0", "r": 11} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.0.0", "r": 8,  "c" : 0.5} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.1", "r": 12} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": "0.1.2", "r": 13} ] }
                """);
        for(int r=0;r<roots.size();r++){
            JqValue data = JqValues.parse(roots.get(r));
            ValueEntity rootValue = new  ValueEntity(null,rootNode,data);
            rootValue.persist();
            values.put(rootNode.name+r,rootValue);
            List<JqValue> datasets = rootValue.data.getField("a").asList();
            for(int i=0; i<datasets.size();i++){
                ValueEntity dataset = new ValueEntity(null,datasetNode,datasets.get(i),List.of(rootValue));
                dataset.persist();
                values.put(datasetNode.name+r+"_"+i,dataset);

                ValueEntity fValue = new ValueEntity(null,fNode,dataset.data.getField("f"),List.of(dataset));
                fValue.persist();
                values.put(fNode.name+r+"_"+i,fValue);
                ValueEntity dValue = new ValueEntity(null,dNode,dataset.data.getField("d"),List.of(dataset));
                dValue.persist();
                values.put(dNode.name+r+"_"+i,dValue);
                ValueEntity rValue = new ValueEntity(null,rNode,dataset.data.getField("r"),List.of(dataset));
                rValue.persist();
                values.put(rNode.name+r+"_"+i,rValue);
                if(dataset.data.has("c")){
                    ValueEntity cValue = new ValueEntity(null,cNode,dataset.data.getField("c"),List.of(dataset));
                    cValue.persist();
                    values.put(cNode.name+r+"_"+i,cValue);
                }
            }
        }
        tm.commit();

        HashedLists<JqValue,ValueService.GroupRangeValue> found = valueService.getRangeValueForDistinctDomainValues(rNode.id,dNode.id,values.get(dNode.name+"0_0").data,values.get(dNode.name+"2_0").data,fNode.id,values.get(fNode.name+"2_0").data,datasetNode.id);
        assertNotNull(found);
        assertEquals(2,found.size());
        assertTrue(found.containsKey(JqString.of("0.1.0")),"missing expected key: "+found.keys());
        assertEquals(1,found.get(JqString.of("0.1.0")).size(),"0.1.0 should have 1 entry: "+found.get(JqString.of("0.1.0")));
        assertEquals(JqNumber.of(11),found.get(JqString.of("0.1.0")).getFirst().rangeValue());
        assertTrue(found.containsKey(JqString.of("0.0.1-EA1")),"missing expected key: "+found.keys());
        assertEquals(2,found.get(JqString.of("0.0.1-EA1")).size(),"0.0.1-EA1 should have two entries: "+found.get(JqString.of("0.0.1-EA1")));
    }
    @Test
    public void getRangeValueForDistinctDomainValues_minMax_numeric_domain() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        RootNode rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("a",".a[]",rootNode);
        datasetNode.persist();
        NodeEntity fNode = new JqNode("f",".f",datasetNode);
        fNode.persist();
        NodeEntity dNode = new JqNode("d",".d",datasetNode);
        dNode.persist();
        NodeEntity rNode = new JqNode("r",".r",datasetNode);
        rNode.persist();
        NodeEntity cNode = new JqNode("c",".c",datasetNode);
        cNode.persist();


        Map<String,ValueEntity> values = new HashMap<>();
        List<String> roots = List.of(
                """
                { "a": [ { "f" : "yay", "d": 2, "r": 10}, { "f" : "nay", "d": 2, "r": 20 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 2, "r": 10}, { "f" : "nay", "d": 2, "r": 22 } ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 3, "r": 11} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 1, "r": 8,  "c" : 0.5} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 4, "r": 12} ] }
                """,
                """
                { "a": [ { "f" : "yay", "d": 5, "r": 13} ] }
                """);
        for(int r=0;r<roots.size();r++){
            JqValue data = JqValues.parse(roots.get(r));
            ValueEntity rootValue = new  ValueEntity(null,rootNode,data);
            rootValue.persist();
            values.put(rootNode.name+r,rootValue);
            List<JqValue> datasets = rootValue.data.getField("a").asList();
            for(int i=0; i<datasets.size();i++){
                ValueEntity dataset = new ValueEntity(null,datasetNode,datasets.get(i),List.of(rootValue));
                dataset.persist();
                values.put(datasetNode.name+r+"_"+i,dataset);

                ValueEntity fValue = new ValueEntity(null,fNode,dataset.data.getField("f"),List.of(dataset));
                fValue.persist();
                values.put(fNode.name+r+"_"+i,fValue);
                ValueEntity dValue = new ValueEntity(null,dNode,dataset.data.getField("d"),List.of(dataset));
                dValue.persist();
                values.put(dNode.name+r+"_"+i,dValue);
                ValueEntity rValue = new ValueEntity(null,rNode,dataset.data.getField("r"),List.of(dataset));
                rValue.persist();
                values.put(rNode.name+r+"_"+i,rValue);
                if(dataset.data.has("c")){
                    ValueEntity cValue = new ValueEntity(null,cNode,dataset.data.getField("c"),List.of(dataset));
                    cValue.persist();
                    values.put(cNode.name+r+"_"+i,cValue);
                }
            }
        }
        tm.commit();
        HashedLists<JqValue,ValueService.GroupRangeValue> found = valueService.getRangeValueForDistinctDomainValues(rNode.id,dNode.id,values.get(dNode.name+"0_0").data,values.get(dNode.name+"2_0").data,fNode.id,values.get(fNode.name+"2_0").data,datasetNode.id);

        assertNotNull(found);
        assertEquals(2,found.size());
        assertTrue(found.containsKey(JqNumber.of(3)),"missing expected key: "+found.keys());
        assertEquals(1,found.get(JqNumber.of(3)).size(),"3 should have 1 entry: "+found.get(JqNumber.of(3)));
        assertEquals(JqNumber.of(11),found.get(JqNumber.of(3)).getFirst().rangeValue());
        assertTrue(found.containsKey(JqNumber.of(2)),"missing expected key: "+found.keys());
        assertEquals(2,found.get(JqNumber.of(2)).size(),"2 should have two entries: "+found.get(JqNumber.of(2)));
    }

    @Test
    public void delete_does_not_cascade_and_delete_ancestor() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        ValueEntity rootValue = new ValueEntity(null,rootNode,JqString.of("a"));
        rootValue.persist();
        ValueEntity aValue = new ValueEntity(null,aNode,JqString.of("a"));
        aValue.sources=List.of(rootValue);
        aValue.persist();
        tm.commit();

        tm.begin();
        aValue.delete();
        tm.commit();

        ValueEntity found = ValueEntity.findById(rootValue.id);
        assertNotNull(found);
    }

    @Test
    public void deleteForFolder_removes_all_folder_values() throws Exception {
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity("deleteForFolder-test");
        group.persist();
        FolderEntity folder = new FolderEntity();
        folder.name = "deleteForFolder-test";
        folder.group = group;
        folder.persist();
        ValueEntity v1 = new ValueEntity(folder, group.root, JqString.of("a"));
        v1.persist();
        ValueEntity v2 = new ValueEntity(folder, group.root, JqString.of("b"));
        v2.persist();
        long v1Id = v1.id;
        long v2Id = v2.id;
        tm.commit();

        valueService.deleteForFolder(folder.id);

        assertNull(ValueEntity.findById(v1Id), "v1 should be deleted");
        assertNull(ValueEntity.findById(v2Id), "v2 should be deleted");
    }


    @Test
    public void delete_does_not_cascade_to_shared_child() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b");
        bNode.sources=List.of(rootNode);
        bNode.persist();

        ValueEntity rootValue = new ValueEntity(null,rootNode,JqString.of("root"));
        rootValue.persist();
        ValueEntity aValue = new ValueEntity(null,aNode,JqString.of("a"));
        aValue.sources=List.of(rootValue);
        aValue.persist();
        ValueEntity bValue = new ValueEntity(null,bNode,JqString.of("b"));
        bValue.sources=List.of(rootValue);
        bValue.persist();
        // X is shared: both aValue and bValue are parents
        ValueEntity xValue = new ValueEntity(null,aNode,JqString.of("x"));
        xValue.sources=List.of(aValue, bValue);
        xValue.persist();
        tm.commit();

        tm.begin();
        valueService.delete(aValue);
        tm.commit();

        // X should still exist because bValue is still a parent
        ValueEntity foundX = ValueEntity.findById(xValue.id);
        assertNotNull(foundX, "shared child X should not be deleted when one parent is removed");
        // bValue should still exist
        ValueEntity foundB = ValueEntity.findById(bValue.id);
        assertNotNull(foundB, "bValue should still exist");
    }

    @Test
    public void delete_cascades_to_exclusive_child() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a");
        aNode.sources=List.of(rootNode);
        aNode.persist();

        ValueEntity rootValue = new ValueEntity(null,rootNode,JqString.of("root"));
        rootValue.persist();
        ValueEntity aValue = new ValueEntity(null,aNode,JqString.of("a"));
        aValue.sources=List.of(rootValue);
        aValue.persist();
        // X has only aValue as parent
        ValueEntity xValue = new ValueEntity(null,aNode,JqString.of("x"));
        xValue.sources=List.of(aValue);
        xValue.persist();
        tm.commit();

        tm.begin();
        valueService.delete(aValue);
        tm.commit();

        // X should be deleted because aValue was its only parent
        ValueEntity foundX = ValueEntity.findById(xValue.id);
        assertNull(foundX, "exclusive child X should be deleted when its only parent is removed");
    }

    @Test
    public void delete_mixed_shared_and_exclusive() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b");
        bNode.sources=List.of(rootNode);
        bNode.persist();

        ValueEntity rootValue = new ValueEntity(null,rootNode,JqString.of("root"));
        rootValue.persist();
        ValueEntity aValue = new ValueEntity(null,aNode,JqString.of("a"));
        aValue.sources=List.of(rootValue);
        aValue.persist();
        ValueEntity bValue = new ValueEntity(null,bNode,JqString.of("b"));
        bValue.sources=List.of(rootValue);
        bValue.persist();
        // X is shared between aValue and bValue
        ValueEntity xValue = new ValueEntity(null,aNode,JqString.of("x"));
        xValue.sources=List.of(aValue, bValue);
        xValue.persist();
        // Y is exclusive to aValue
        ValueEntity yValue = new ValueEntity(null,aNode,JqString.of("y"));
        yValue.sources=List.of(aValue);
        yValue.persist();
        tm.commit();

        tm.begin();
        valueService.delete(aValue);
        tm.commit();

        // X should survive (shared with bValue)
        ValueEntity foundX = ValueEntity.findById(xValue.id);
        assertNotNull(foundX, "shared child X should survive");
        // Y should be deleted (exclusive to aValue)
        ValueEntity foundY = ValueEntity.findById(yValue.id);
        assertNull(foundY, "exclusive child Y should be deleted");
    }

    @Test
    public void deleteDescendantValues_preserves_shared_descendants() throws Exception {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a", ".a");
        aNode.sources = List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b", ".b");
        bNode.sources = List.of(rootNode);
        bNode.persist();

        ValueEntity rootValue = new ValueEntity(null, rootNode, JqString.of("root"));
        rootValue.persist();
        ValueEntity aValue = new ValueEntity(null, aNode, JqString.of("a"));
        aValue.sources = List.of(rootValue);
        aValue.persist();
        ValueEntity bValue = new ValueEntity(null, bNode, JqString.of("b"));
        bValue.sources = List.of(rootValue);
        bValue.persist();
        // shared: child of both aValue and bValue
        ValueEntity sharedValue = new ValueEntity(null, aNode, JqString.of("shared"));
        sharedValue.sources = List.of(aValue, bValue);
        sharedValue.persist();
        // exclusive: child of aValue only
        ValueEntity exclusiveValue = new ValueEntity(null, aNode, JqString.of("exclusive"));
        exclusiveValue.sources = List.of(aValue);
        exclusiveValue.persist();
        tm.commit();

        tm.begin();
        int deleted = valueService.deleteDescendantValues(rootValue, aNode);
        // verify within same transaction using native SQL to bypass L1 cache
        long aCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", aValue.id).getSingleResult()).longValue();
        long exclusiveCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", exclusiveValue.id).getSingleResult()).longValue();
        long sharedCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", sharedValue.id).getSingleResult()).longValue();
        tm.commit();

        // aValue (parentCount=1) and exclusiveValue (parentCount=1) should be deleted
        // sharedValue (parentCount=2 from aValue+bValue) should survive
        assertEquals(0, aCount, "aValue should be deleted (single parent)");
        assertEquals(0, exclusiveCount, "exclusive descendant should be deleted");
        assertEquals(1, sharedCount, "shared descendant should survive");
        assertEquals(2, deleted, "aValue and exclusiveValue should be deleted");
    }

    @Test
    public void purge_removes_subtree_preserves_external() throws Exception {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a", ".a");
        aNode.sources = List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b", ".b");
        bNode.sources = List.of(rootNode);
        bNode.persist();

        ValueEntity rootValue = new ValueEntity(null, rootNode, JqString.of("root"));
        rootValue.persist();
        // aValue is the purge target
        ValueEntity aValue = new ValueEntity(null, aNode, JqString.of("a"));
        aValue.sources = List.of(rootValue);
        aValue.persist();
        ValueEntity bValue = new ValueEntity(null, bNode, JqString.of("b"));
        bValue.sources = List.of(rootValue);
        bValue.persist();
        // child only reachable via aValue
        ValueEntity childOfA = new ValueEntity(null, aNode, JqString.of("childOfA"));
        childOfA.sources = List.of(aValue);
        childOfA.persist();
        // shared child with external parent bValue
        ValueEntity sharedChild = new ValueEntity(null, aNode, JqString.of("shared"));
        sharedChild.sources = List.of(aValue, bValue);
        sharedChild.persist();
        tm.commit();

        tm.begin();
        int purged = valueService.purge(aValue);
        long aCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", aValue.id).getSingleResult()).longValue();
        long childCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", childOfA.id).getSingleResult()).longValue();
        long sharedCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", sharedChild.id).getSingleResult()).longValue();
        long bCount = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM value WHERE id = :id")
                .setParameter("id", bValue.id).getSingleResult()).longValue();
        tm.commit();

        // aValue and childOfA should be gone
        assertEquals(0, aCount, "purge target should be deleted");
        assertEquals(0, childCount, "exclusive child should be deleted");
        // shared child and bValue should survive
        assertEquals(1, sharedCount, "shared child should survive (external parent bValue)");
        assertEquals(1, bCount, "bValue should survive");
        assertEquals(2, purged, "should delete aValue (root) + childOfA (exclusive) = 2");
    }

    @Test
    public void lazy_data() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqValues.parse("{\"this\":{ \"is\":{\"silly\":\"yes\"}}}"));
        rootValue01.persist();
        tm.commit();

        rootValue01 = null;

        tm.begin();
        List<ValueEntity> found = valueService.getValues(rootNode);
        assertEquals(1, found.size());
        for(ValueEntity v : found){
            assertNotNull(v.data, "data should be available from 2LC");
        }
        tm.commit();


    }

    @Test
    public void getAncestor_single_ancestor() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity abNode = new JqNode("ab");
        abNode.sources=List.of(aNode);
        abNode.persist();
        NodeEntity abcNode = new JqNode("abc");
        abcNode.sources=List.of(abNode);
        abcNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqValues.parse("111"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqValues.parse("222"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqValues.parse("11"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();

        ValueEntity aValue02 = new ValueEntity(null,aNode,JqValues.parse("22"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity abValue01 = new ValueEntity(null,abNode,JqValues.parse("1"));
        abValue01.sources=List.of(aValue01);
        abValue01.persist();
        ValueEntity abValue02 = new ValueEntity(null,abNode,JqValues.parse("2"));
        abValue02.sources=List.of(aValue02);
        abValue02.persist();

        ValueEntity abcValue01 = new ValueEntity(null,abcNode,JqValues.parse("{\"a\":123,\"b\":456}"));//matching value to find fingerprint
        abcValue01.sources=List.of(abValue01);
        abcValue01.persist();
        ValueEntity abcValue02 = new ValueEntity(null,abcNode,JqValues.parse("{\"a\":123,\"b\":456}"));
        abcValue02.sources=List.of(abValue02);
        abcValue02.persist();
        tm.commit();

        List<ValueEntity> found =  valueService.getAncestor(abValue01,aNode);

        assertNotNull(found);
        assertEquals(1, found.size());
        assertTrue(found.contains(aValue01));
    }

    @Test
    public void getGroupedValues() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();

        NodeEntity bNode = new JqNode("b");
        bNode.sources=List.of(rootNode);
        bNode.persist();

        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqString.of("root01"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqString.of("root02"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqString.of("a01"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();
        ValueEntity aValue02 = new ValueEntity(null,aNode,JqString.of("a02"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity bValue01 = new ValueEntity(null,bNode,JqString.of("b01"));
        bValue01.sources=List.of(rootValue01);
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,JqString.of("b02"));
        bValue02.sources=List.of(rootValue02);
        bValue02.persist();

        List<JqValue> jsons = valueService.getGroupedValues(rootNode.id);

        assertEquals(2,jsons.size(),"expect to find two entries: "+jsons);

        JqValue entry = jsons.get(0);
        assertNotNull(entry);
        assertInstanceOf(JqObject.class,entry);
        JqObject obj =  (JqObject) entry;
        assertTrue(obj.has("a"),"first entry should have a field: "+obj.toJsonString());
        assertTrue(obj.has("b"),"first entry should have b field: "+obj.toJsonString());
        entry = jsons.get(1);
        assertNotNull(entry);
        assertInstanceOf(JqObject.class,entry);
        obj =  (JqObject) entry;
        assertTrue(obj.has("a"),"second entry should have a field: "+obj.toJsonString());
        assertTrue(obj.has("b"),"second entry should have b field: "+obj.toJsonString());

        tm.commit();
    }

    @Test
    public void findMatchingFingerprint_deep_ancestry_json_value() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity abNode = new JqNode("ab");
        abNode.sources=List.of(aNode);
        abNode.persist();
        NodeEntity abcNode = new JqNode("abc");
        abcNode.sources=List.of(abNode);
        abcNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqValues.parse("111"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqValues.parse("222"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqValues.parse("11"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();

        ValueEntity aValue02 = new ValueEntity(null,aNode,JqValues.parse("22"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity abValue01 = new ValueEntity(null,abNode,JqValues.parse("1"));
        abValue01.sources=List.of(aValue01);
        abValue01.persist();
        ValueEntity abValue02 = new ValueEntity(null,abNode,JqValues.parse("2"));
        abValue02.sources=List.of(aValue02);
        abValue02.persist();

        ValueEntity abcValue01 = new ValueEntity(null,abcNode,JqValues.parse("{\"a\":123,\"b\":456}"));//matching value to find fingerprint
        abcValue01.sources=List.of(abValue01);
        abcValue01.persist();
        ValueEntity abcValue02 = new ValueEntity(null,abcNode,JqValues.parse("{\"a\":123,\"b\":456}"));
        abcValue02.sources=List.of(abValue02);
        abcValue02.persist();
        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(aNode,rootNode,abcValue01,null,null,-1,-1,true);



        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(aValue01),found.toString());
        assertTrue(found.contains(aValue02),found.toString());

    }
    @Test
    public void findMatchingFingerprint_integer_value() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity abNode = new JqNode("ab");
        abNode.sources=List.of(aNode);
        abNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqValues.parse("111"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqValues.parse("222"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqValues.parse("11"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();

        ValueEntity aValue02 = new ValueEntity(null,aNode,JqValues.parse("22"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity abValue01 = new ValueEntity(null,abNode,JqValues.parse("67"));
        abValue01.sources=List.of(aValue01);
        abValue01.persist();
        ValueEntity abValue02 = new ValueEntity(null,abNode,JqValues.parse("67"));
        abValue02.sources=List.of(aValue02);
        abValue02.persist();
        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(aNode,rootNode,abValue01,null,null,-1,-1,true);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(aValue01),found.toString());
        assertTrue(found.contains(aValue02),found.toString());

    }

    @Test
    public void findMatchingFingerprint_cousin() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity aaNode = new JqNode("aa");
        aaNode.sources=List.of(aNode);
        aaNode.persist();
        NodeEntity bNode = new JqNode("b");
        bNode.sources=List.of(rootNode);
        bNode.persist();
        NodeEntity bbNode = new JqNode("bb");
        bbNode.sources=List.of(bNode);
        bbNode.persist();

        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqString.of("root1"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqString.of("root2"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqString.of("a1"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();
        ValueEntity aValue02 = new ValueEntity(null,aNode,JqString.of("a2"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity aaValue01 = new ValueEntity(null,aaNode,JqString.of("fp"));
        aaValue01.sources=List.of(aValue01);
        aaValue01.persist();
        ValueEntity aaValue02 = new ValueEntity(null,aaNode,JqString.of("fp"));
        aaValue02.sources=List.of(aValue02);
        aaValue02.persist();

        ValueEntity bValue01 = new ValueEntity(null,bNode,JqString.of("b1"));
        bValue01.sources=List.of(rootValue01);
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,JqString.of("b2"));
        bValue02.sources=List.of(rootValue02);
        bValue02.persist();

        ValueEntity bbValue01 = new ValueEntity(null,bbNode,JqString.of("bb1"));
        bbValue01.sources=List.of(bValue01);
        bbValue01.persist();
        ValueEntity bbValue02 = new ValueEntity(null,bbNode,JqString.of("bb2"));
        bbValue02.sources=List.of(bValue02);
        bbValue02.persist();
        tm.commit();

        List<ValueEntity> found = valueService.findMatchingFingerprint(bbNode,rootNode,aaValue01,null,null,-1,-1,true);
        assertTrue(found.contains(bbValue01),"found should contain bbValue01: "+found.toString());
        assertTrue(found.contains(bbValue02),"found should contain bbValue02: "+found.toString());

    }

    @Test
    public void findMatchingFingerprint() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();

        NodeGroupEntity group = new NodeGroupEntity("findMatchingFingerprint");
        group.persist();
        NodeEntity rootNode = group.root;
        NodeEntity aNode = new JqNode("a");
        aNode.group = group;
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b");
        bNode.group = group;
        bNode.sources=List.of(rootNode);
        bNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqString.of("root1"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqString.of("root2"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqString.of("a"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();

        ValueEntity aValue02 = new ValueEntity(null,aNode,JqString.of("a"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity bValue01 = new ValueEntity(null,bNode,JqString.of("b1"));
        bValue01.sources=List.of(rootValue01);
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,JqString.of("b2"));
        bValue02.sources=List.of(rootValue02);
        bValue02.persist();
        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(rootNode,rootNode,aValue01,bNode);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(rootValue01),found.toString());
        assertTrue(found.contains(rootValue02),found.toString());

        assertEquals(rootValue01,found.get(0),found.toString());
        assertEquals(rootValue02,found.get(1),found.toString());

    }
    @Test @Disabled("not supported yet")
    public void findMatchingFingerprint_domain_ancestor_of_groupBy() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a[]",rootNode);
        aNode.persist();
        NodeEntity tNode = new JqNode("t",".t",rootNode);
        tNode.persist();
        NodeEntity bNode = new JqNode("b",".b",aNode);
        bNode.persist();
        NodeEntity cNode = new JqNode("c",".c",aNode);
        cNode.persist();
        NodeEntity dNode = new JqNode("d",".d",aNode);
        dNode.persist();

        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqValues.parse(
                """
                { "t": 1, "a": [ {"b" : 1, "c" : 1, "d" : 1} ] }
                """
        ));
        rootValue01.persist();
        ValueEntity tValue01 = new ValueEntity(null,tNode,rootValue01.data.getField("t"),List.of(rootValue01));
        tValue01.persist();
        ValueEntity aValue01 = new ValueEntity(null,aNode,rootValue01.data.getField("a").getElement(0),List.of(rootValue01));
        aValue01.persist();
        ValueEntity bValue01 = new ValueEntity(null,bNode,aValue01.data.getField("b"),List.of(aValue01));
        bValue01.persist();
        ValueEntity cValue01 = new ValueEntity(null,cNode,aValue01.data.getField("c"),List.of(aValue01));
        cValue01.persist();
        ValueEntity dValue01 = new ValueEntity(null,dNode,aValue01.data.getField("d"),List.of(aValue01));
        dValue01.persist();
        tm.commit();

        List<ValueEntity> found = valueService.findMatchingFingerprint(
                bNode,aNode,dValue01,cNode);
    }
    @Test
    public void findMatchingFingerprint_previous() throws SystemException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a[]",rootNode);
        aNode.persist();
        NodeEntity dNode = new JqNode("d",".d",aNode);
        dNode.persist();
        NodeEntity rNode = new JqNode("r",".r",aNode);
        rNode.persist();
        NodeEntity fNode = new JqNode("f",".f",aNode);
        fNode.persist();

        ValueEntity rootValue = new ValueEntity(null,rootNode,JqValues.parse(
                """
                { "a" : [
                    { "d" : 1, "r" : 1, "f" : "a"},
                    { "d" : 1, "r" : 1, "f" : "b"},
                    { "d" : 1, "r" : 1, "f" : "c"},
                    { "d" : 2, "r" : 2, "f" : "a"},
                    { "d" : 2, "r" : 2, "f" : "b"},
                    { "d" : 2, "r": 2, "f" : "c"}
                ]}
                """
        ));
        rootValue.persist();
        for(int i=0; i<rootValue.data.getField("a").length(); i++){
            JqValue datum = rootValue.data.getField("a").getElement(i);
            ValueEntity aValue = new ValueEntity(null,aNode,datum,List.of(rootValue));
            aValue.persist();
            ValueEntity dValue = new ValueEntity(null,dNode,datum.getField("d"),List.of(aValue));
            dValue.persist();
            ValueEntity rValue = new ValueEntity(null,rNode,datum.getField("r"),List.of(aValue));
            rValue.persist();
            ValueEntity fValue = new ValueEntity(null,fNode,datum.getField("f"),List.of(aValue));
            fValue.persist();
        }
    }

    @Test
    public void findMatchingFingerprint_sibling() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a");
        aNode.sources=List.of(rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b");
        bNode.sources=List.of(rootNode);
        bNode.persist();
        NodeEntity cNode = new JqNode("c");
        cNode.sources=List.of(rootNode);
        cNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqString.of("root1"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqString.of("root2"));
        rootValue02.persist();

        ValueEntity aValue01 = new ValueEntity(null,aNode,JqString.of("a"));
        aValue01.sources=List.of(rootValue01);
        aValue01.persist();

        ValueEntity aValue02 = new ValueEntity(null,aNode,JqString.of("a"));
        aValue02.sources=List.of(rootValue02);
        aValue02.persist();

        ValueEntity bValue01 = new ValueEntity(null,bNode,JqString.of("b1"));
        bValue01.sources=List.of(rootValue01);
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,JqString.of("b2"));
        bValue02.sources=List.of(rootValue02);
        bValue02.persist();


        ValueEntity cValue01 = new ValueEntity(null,cNode,JqString.of("c1"));
        cValue01.sources=List.of(rootValue01);
        cValue01.persist();
        ValueEntity cValue02 = new ValueEntity(null,cNode,JqString.of("c2"));
        cValue02.sources=List.of(rootValue02);
        cValue02.persist();


        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(cNode,rootNode,aValue01,bNode);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(cValue01),found.toString());
        assertTrue(found.contains(cValue02),found.toString());

        assertEquals(cValue01,found.get(0),found.toString());
        assertEquals(cValue02,found.get(1),found.toString());

    }
    @Test
    public void findMatchingFingerprint_sorting_cousin_reverse() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a",rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b",rootNode);
        bNode.persist();
        NodeEntity cNode = new JqNode("c",".c",rootNode);
        cNode.persist();
        NodeEntity caNode = new JqNode("ca",".ca",List.of(cNode,aNode));
        caNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,
            JqValues.parse("""
            { "a" : "a", "b" : "b1", "c" : "c1", "ca" : "ca1" }
            """));
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,
                JqValues.parse("""
            { "a" : "a", "b" : "b2", "c" : "c1", "ca" : "ca2" }
            """));
        rootValue01.persist();
        // a values
        ValueEntity aValue01 = new ValueEntity(null,aNode,rootValue01.data.getField("a"),List.of(rootValue01));
        aValue01.persist();
        ValueEntity aValue02 = new ValueEntity(null,aNode,rootValue02.data.getField("a"),List.of(rootValue02));
        aValue02.persist();
        // b values
        ValueEntity bValue01 = new ValueEntity(null,bNode,rootValue01.data.getField("b"),List.of(rootValue01));
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,rootValue02.data.getField("b"),List.of(rootValue02));
        bValue02.persist();
        // c values
        ValueEntity cValue01 = new ValueEntity(null,cNode,rootValue01.data.getField("c"),List.of(rootValue01));
        cValue01.persist();
        ValueEntity cValue02 = new ValueEntity(null,cNode,rootValue02.data.getField("c"),List.of(rootValue02));
        cValue02.persist();
        // ca values
        ValueEntity caValue01 = new ValueEntity(null,caNode,rootValue01.data.getField("ca"),List.of(cValue01,aValue01));
        caValue01.persist();
        ValueEntity caValue02 = new ValueEntity(null,caNode,rootValue02.data.getField("ca"),List.of(cValue02,aValue02));
        caValue02.persist();

        tm.commit();

        List<ValueEntity> found = valueService.findMatchingFingerprint(caNode,rootNode,aValue01,bNode,null,-1,-1,false);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(caValue01),found.toString());
        assertTrue(found.contains(caValue02),found.toString());

        assertEquals(caValue01,found.get(0),found.toString());
        assertEquals(caValue02,found.get(1),found.toString());

    }
    @Test
    public void findMatchingFingerprint_sorting_cousin() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity aNode = new JqNode("a",".a",rootNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b",rootNode);
        bNode.persist();
        NodeEntity cNode = new JqNode("c",".c",rootNode);
        cNode.persist();
        NodeEntity caNode = new JqNode("c",".ca",List.of(cNode,aNode));
        caNode.persist();


        ValueEntity rootValue01 = new ValueEntity(null,rootNode,
                JqValues.parse("""
            { "a" : "a", "b" : "b1", "c" : "c1", "ca" : "ca1" }
            """));
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,
                JqValues.parse("""
            { "a" : "a", "b" : "b2", "c" : "c1", "ca" : "ca2" }
            """));
        rootValue01.persist();
        // a values
        ValueEntity aValue01 = new ValueEntity(null,aNode,rootValue01.data.getField("a"),List.of(rootValue01));
        aValue01.persist();
        ValueEntity aValue02 = new ValueEntity(null,aNode,rootValue02.data.getField("a"),List.of(rootValue02));
        aValue02.persist();
        // b values
        ValueEntity bValue01 = new ValueEntity(null,bNode,rootValue01.data.getField("b"),List.of(rootValue01));
        bValue01.persist();
        ValueEntity bValue02 = new ValueEntity(null,bNode,rootValue02.data.getField("b"),List.of(rootValue02));
        bValue02.persist();
        // c values
        ValueEntity cValue01 = new ValueEntity(null,cNode,rootValue01.data.getField("c"),List.of(rootValue01));
        cValue01.persist();
        ValueEntity cValue02 = new ValueEntity(null,cNode,rootValue02.data.getField("c"),List.of(rootValue02));
        cValue02.persist();
        // ca values
        ValueEntity caValue01 = new ValueEntity(null,caNode,rootValue01.data.getField("ca"),List.of(cValue01,aValue01));
        caValue01.persist();
        ValueEntity caValue02 = new ValueEntity(null,caNode,rootValue02.data.getField("ca"),List.of(cValue02,aValue02));
        caValue02.persist();

        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(caNode,rootNode,aValue01,bNode);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(caValue01),found.toString());
        assertTrue(found.contains(caValue02),found.toString());

        assertEquals(caValue01,found.get(0),found.toString());
        assertEquals(caValue02,found.get(1),found.toString());

    }
    @Test
    public void findMatchingFingerprint_dataset_sibling() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity("findMatchingFingeprint_dataset_siblilng");
        group.persist();
        NodeEntity rootNode = group.root;
        NodeEntity aNode = new JqNode("a",".a[]",List.of(rootNode));
        //aNode.group=group;
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b",List.of(aNode));
        //bNode.group=group;
        bNode.persist();
        NodeEntity cNode = new JqNode("c",".c",List.of(aNode));
        //cNode.group=group;
        cNode.persist();
        NodeEntity dNode = new JqNode("d",".d",List.of(aNode));
        //dNode.group=group;
        dNode.persist();


        ValueEntity rootValue = new ValueEntity(null,rootNode,JqValues.parse("""
                { "a": [ { "b" : 1, "c" : "cat", "d" : 1}, { "b" : 2, "c" : "cat", "d" : 2 } ] }
                """));
        rootValue.persist();
        ValueEntity a1 = new ValueEntity(null,aNode,rootValue.data.getField("a").getElement(0),List.of(rootValue));
        a1.persist();
        ValueEntity a2 = new ValueEntity(null,aNode,rootValue.data.getField("a").getElement(1),List.of(rootValue));
        a2.persist();

        ValueEntity b1 = new ValueEntity(null,bNode,a1.data.getField("b"),List.of(a1));
        b1.persist();
        ValueEntity b2 = new ValueEntity(null,bNode,a2.data.getField("b"),List.of(a2));
        b2.persist();

        ValueEntity c1 = new ValueEntity(null,cNode,a1.data.getField("c"),List.of(a1));
        c1.persist();
        ValueEntity c2 = new ValueEntity(null,cNode,a2.data.getField("c"),List.of(a2));
        c2.persist();

        ValueEntity d1 = new ValueEntity(null,cNode,a1.data.getField("d"),List.of(a1));
        d1.persist();
        ValueEntity d2 = new ValueEntity(null,cNode,a2.data.getField("d"),List.of(a2));
        d2.persist();
        tm.commit();

        List<ValueEntity> found = valueService.findMatchingFingerprint(
                bNode,
                aNode,
                c1,
                dNode,
                d1,
                null,
                2,
                0,
                false
        );

        assertTrue(found.contains(b1),"missing b1");
        assertTrue(found.contains(b2),"missing b2");
    }
    @Test
    public void findMatchingFingerprint_dataset_cousin() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity("findMatchingFingerprint_dataset_cousin");
        group.persist();
        NodeEntity rootNode = group.root;
        NodeEntity aNode = new JqNode("a",".a[]",List.of(rootNode));
        aNode.group=group;
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b",List.of(aNode));
        bNode.group=group;
        bNode.persist();
        NodeEntity cNode = new JqNode("c",".c",List.of(aNode));
        cNode.group=group;
        cNode.persist();
        NodeEntity baNode = new JqNode("ba",".ba",List.of(bNode));
        baNode.group=group;
        baNode.persist();
        NodeEntity caNode = new JqNode("ca",".ca",List.of(cNode));
        caNode.group=group;
        caNode.persist();



        ValueEntity rootValue01 = new ValueEntity(null,rootNode,JqString.of("root1"));
        rootValue01.persist();
        ValueEntity rootValue02 = new ValueEntity(null,rootNode,JqString.of("root2"));
        rootValue02.persist();

        ValueEntity aValue011 = new ValueEntity(null,aNode,JqString.of("a11"));
        aValue011.sources=List.of(rootValue01);
        aValue011.persist();
        ValueEntity aValue012 = new ValueEntity(null,aNode,JqString.of("a12"));
        aValue012.sources=List.of(rootValue01);
        aValue012.persist();

        ValueEntity aValue021 = new ValueEntity(null,aNode,JqString.of("a21"));
        aValue021.sources=List.of(rootValue02);
        aValue021.persist();
        ValueEntity aValue022 = new ValueEntity(null,aNode,JqString.of("a22"));
        aValue022.sources=List.of(rootValue02);
        aValue022.persist();

        ValueEntity bValue011 = new ValueEntity(null,bNode,JqString.of("b11"));
        bValue011.sources=List.of(aValue011);
        bValue011.persist();
        ValueEntity bValue012 = new ValueEntity(null,bNode,JqString.of("b12"));
        bValue012.sources=List.of(aValue012);
        bValue012.persist();

        ValueEntity bValue021 = new ValueEntity(null,bNode,JqString.of("b21"));
        bValue021.sources=List.of(aValue021);
        bValue021.persist();
        ValueEntity bValue022 = new ValueEntity(null,bNode,JqString.of("b22"));
        bValue022.sources=List.of(aValue022);
        bValue022.persist();

        ValueEntity baValue011 = new ValueEntity(null,baNode,JqString.of("ba11"));
        baValue011.sources=List.of(bValue011);
        baValue011.persist();
        ValueEntity baValue012 = new ValueEntity(null,baNode,JqString.of("ba12"));
        baValue012.sources=List.of(bValue012);
        baValue012.persist();

        ValueEntity baValue021 = new ValueEntity(null,baNode,JqString.of("ba21"));
        baValue021.sources=List.of(bValue021);
        baValue021.persist();
        ValueEntity baValue022 = new ValueEntity(null,baNode,JqString.of("ba22"));
        baValue022.sources=List.of(bValue022);
        baValue022.persist();

        ValueEntity cValue011 = new ValueEntity(null,cNode,JqString.of("c11"));
        cValue011.sources=List.of(aValue011);
        cValue011.persist();
        ValueEntity cValue012 = new ValueEntity(null,cNode,JqString.of("c12"));
        cValue012.sources=List.of(aValue012);
        cValue012.persist();

        ValueEntity cValue021 = new ValueEntity(null,cNode,JqString.of("c21"));
        cValue021.sources=List.of(aValue021);
        cValue021.persist();
        ValueEntity cValue022 = new ValueEntity(null,cNode,JqString.of("c22"));
        cValue022.sources=List.of(aValue022);
        cValue022.persist();

        ValueEntity caValue011 = new ValueEntity(null,caNode,JqString.of("ca11"));
        caValue011.sources=List.of(cValue011);
        caValue011.persist();
        ValueEntity caValue012 = new ValueEntity(null,caNode,JqString.of("fp"));
        caValue012.sources=List.of(cValue012);
        caValue012.persist();

        ValueEntity caValue021 = new ValueEntity(null,caNode,JqString.of("ca21"));
        caValue021.sources=List.of(cValue021);
        caValue021.persist();
        ValueEntity caValue022 = new ValueEntity(null,caNode,JqString.of("fp"));
        caValue022.sources=List.of(cValue022);
        caValue022.persist();

        tm.commit();


        List<ValueEntity> found = valueService.findMatchingFingerprint(caNode,aNode,caValue022,baNode);

        assertNotNull(found);
        assertEquals(2,found.size(),found.toString());
        assertTrue(found.contains(caValue012),found.toString());
        assertTrue(found.contains(caValue022),found.toString());

        assertEquals(caValue012,found.get(0),found.toString());
        assertEquals(caValue022,found.get(1),found.toString());

    }

    //why did we need values to be sorted? They get sorted by node when calculating
    @Test @Disabled
    public void persist_fixes_source_order() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity root = new RootNode();
        root.persist();
        NodeEntity a = new JqNode("a");
        a.sources=List.of(root);
        NodeEntity ab = new JqNode("ab");
        ab.sources=List.of(a);
        ab.persist();
        NodeEntity ac = new JqNode("ac");
        ac.sources=List.of(a);
        NodeEntity abc = new JqNode("abc");
        abc.sources=List.of(ab,ac,a,root);
        abc.persist();

        ValueEntity vr = new ValueEntity();
        vr.persist();
        ValueEntity va = new ValueEntity();
        va.sources=List.of(vr);
        va.persist();
        ValueEntity vab = new ValueEntity();
        vab.sources=List.of(va);
        vab.persist();
        ValueEntity vac = new ValueEntity();
        vac.sources=List.of(va);
        vac.persist();
        ValueEntity vabc =  new ValueEntity();
        vabc.sources=List.of(vab,vac,va,vr);
        vabc.persist();
        tm.commit();

        tm.begin();
        try{
            ValueEntity found = valueService.byId(vabc.id);
            List<ValueEntity> sources = found.sources;
            assertNotNull(sources);
            assertEquals(4, sources.size());

            assertTrue(sources.indexOf(va) < sources.indexOf(vab),"va should come before vab");
            assertTrue(sources.indexOf(va) < sources.indexOf(vac),"va should come before vac");
            assertTrue(sources.indexOf(vr) < sources.indexOf(va),"vr should come before va");
        }finally {
            tm.commit();
        }

    }

    @Test
    public void getValues() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity root = new RootNode();
        root.persist();
        NodeEntity alpha = new JqNode("alpha");
        alpha.sources=List.of(root);
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo");
        bravo.sources=List.of(root);
        bravo.persist();
        NodeEntity bravobravo = new JqNode("bravobravo");
        bravobravo.sources=List.of(bravo);
        bravobravo.persist();

        ValueEntity rootValue = new ValueEntity();
        rootValue.node = root;
        rootValue.persist();

        ValueEntity alphaValue = new ValueEntity();
        alphaValue.node = alpha;
        alphaValue.sources = List.of(rootValue);
        alphaValue.persist();

        ValueEntity bravoValue = new ValueEntity();
        bravoValue.node = bravo;
        bravoValue.sources = List.of(rootValue);
        bravoValue.persist();

        ValueEntity bravobravoValue = new ValueEntity();
        bravobravoValue.node = bravobravo;
        bravobravoValue.sources = List.of(bravoValue);
        bravobravoValue.persist();
        tm.commit();

        List<ValueEntity> values = valueService.getValues(root);
        assertNotNull(values,"result should not be null");
        assertEquals(1,values.size(),"result should contain 1 value: "+values);
        assertTrue(values.contains(rootValue),"result should contain root value: "+values);

    }
    @Test
    public void getDescendantValues_value_node() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity root = new JqNode("root");
        root.persist();
        NodeEntity alpha = new JqNode("alpha");
        alpha.sources=List.of(root);
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo");
        bravo.sources=List.of(root);
        bravo.persist();
        NodeEntity bravobravo = new JqNode("bravobravo");
        bravobravo.sources=List.of(bravo);
        bravobravo.persist();

        ValueEntity rootValue = new ValueEntity();
        rootValue.node = root;
        rootValue.persist();

        ValueEntity alphaValue = new ValueEntity();
        alphaValue.node = alpha;
        alphaValue.sources = List.of(rootValue);
        alphaValue.persist();

        ValueEntity bravoValue = new ValueEntity();
        bravoValue.node = bravo;
        bravoValue.sources = List.of(rootValue);
        bravoValue.persist();

        ValueEntity bravobravoValue = new ValueEntity();
        bravobravoValue.node = bravobravo;
        bravobravoValue.sources = List.of(bravoValue);
        bravobravoValue.persist();

        tm.commit();

        List<ValueEntity> found = valueService.getDescendantValues(rootValue,bravobravo);

        assertFalse(found.contains(rootValue),"descendants should not include self: "+found);
        assertTrue(found.contains(bravobravoValue),"descendants should include value from target node: "+found);

        List<Value> foundValues = valueService.getDescendantValues(rootValue.getId(),List.of(bravobravo.getId()));
        List<Long> foundValueIds = foundValues.stream().map(Value::id).toList();
        assertFalse(foundValueIds.contains(rootValue.getId()),"descendants should not include self: "+foundValueIds);
        assertTrue(foundValueIds.contains(bravobravoValue.getId()),"descendants should include value from target node: "+foundValues);
    }

    @Test
    public void getDescendantValues_excludes_root_when_same_node() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        // Single node — all values belong to the same node type
        NodeEntity node = new JqNode("sametype");
        node.persist();

        // root → child → grandchild, all on the same node
        ValueEntity rootValue = new ValueEntity(null, node, JqString.of("root-data"));
        rootValue.persist();

        ValueEntity childValue = new ValueEntity(null, node, JqString.of("child-data"));
        childValue.sources = List.of(rootValue);
        childValue.persist();

        ValueEntity grandchildValue = new ValueEntity(null, node, JqString.of("grandchild-data"));
        grandchildValue.sources = List.of(childValue);
        grandchildValue.persist();
        tm.commit();

        // Query descendants of rootValue filtered to the SAME node type
        List<ValueEntity> found = valueService.getDescendantValues(rootValue, node);

        assertFalse(found.contains(rootValue),
            "root value should not appear in its own descendants even when node types match");
        assertTrue(found.contains(childValue),
            "child value should be in descendants");
        assertTrue(found.contains(grandchildValue),
            "grandchild value should be in descendants");
        assertEquals(2, found.size(),
            "should find exactly 2 descendants: " + found);

        List<Value> foundValue = valueService.getDescendantValues(rootValue.getId(),List.of(node.getId()));
        List<Long> foundValueIds = foundValue.stream().map(Value::id).toList();
        assertFalse(foundValueIds.contains(rootValue.id),"root value should not appear in its own descendants even when node types match");
        assertTrue(foundValueIds.contains(childValue.id),"child value should be in descendants");
        assertTrue(foundValueIds.contains(grandchildValue.id),"grandchild value should be in descendants");
        assertEquals(2,foundValue.size(),"should find exactly 2 descendants: " + foundValue);
    }
    @Test
    public void getDescendantValues_filter_multiple_nodes() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity root = new RootNode();
        root.persist();
        NodeEntity one = new JqNode("one",".one",root);
        one.persist();
        NodeEntity two = new JqNode("two",".two",root);
        two.persist();
        NodeEntity three = new JqNode("three",".three",root);
        three.persist();


        ValueEntity rootValue = new ValueEntity(null, root, JqString.of("root"));
        rootValue.persist();

        ValueEntity oneValue = new ValueEntity(null, one, JqString.of("one"),List.of(rootValue));
        oneValue.persist();

        ValueEntity twoValue = new ValueEntity(null, two, JqString.of("two"),List.of(rootValue));
        twoValue.persist();

        ValueEntity threeValue = new ValueEntity(null, three, JqString.of("three"),List.of(rootValue));
        threeValue.persist();
        tm.commit();

        List<Value> found = valueService.getDescendantValues(rootValue.id,List.of(one.id,two.id));
        assertEquals(2,found.size(),"expect to find two values: "+found);
        List<Long> valueIds =  found.stream().map(Value::id).toList();
        assertTrue(valueIds.contains(oneValue.id),"one value should be in descendants");
        assertTrue(valueIds.contains(twoValue.id),"two value should be in descendants");
        assertFalse(valueIds.contains(threeValue.id),"three value should not b in descendants");


    }

        @Test
    public void getDescendantValuesByNodes_excludes_root_when_same_node() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity node = new JqNode("sametype");
        node.persist();

        ValueEntity rootValue = new ValueEntity(null, node, JqString.of("root-data"));
        rootValue.persist();

        ValueEntity childValue = new ValueEntity(null, node, JqString.of("child-data"));
        childValue.sources = List.of(rootValue);
        childValue.persist();

        ValueEntity grandchildValue = new ValueEntity(null, node, JqString.of("grandchild-data"));
        grandchildValue.sources = List.of(childValue);
        grandchildValue.persist();
        tm.commit();

        Map<Long, List<ValueEntity>> found = valueService.getDescendantValuesByNodes(rootValue, List.of(node));

        List<ValueEntity> values = found.getOrDefault(node.getId(), List.of());
        assertFalse(values.contains(rootValue),
            "root value should not appear in its own descendants even when node types match");
        assertTrue(values.contains(childValue),
            "child value should be in descendants");
        assertTrue(values.contains(grandchildValue),
            "grandchild value should be in descendants");
        assertEquals(2, values.size(),
            "should find exactly 2 descendants: " + values);
    }

    @Test
    public void getNodeDescendantValues_node() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity root = new JqNode("root");
        root.persist();
        NodeEntity alpha = new JqNode("alpha");
        alpha.sources=List.of(root);
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo");
        bravo.sources=List.of(root);
        bravo.persist();
        NodeEntity bravobravo = new JqNode("bravobravo");
        bravobravo.sources=List.of(bravo);
        bravobravo.persist();

        ValueEntity rootValue = new ValueEntity();
        rootValue.node = root;
        rootValue.persist();

        ValueEntity alphaValue = new ValueEntity();
        alphaValue.node = alpha;
        alphaValue.sources = List.of(rootValue);
        alphaValue.persist();

        ValueEntity bravoValue = new ValueEntity();
        bravoValue.node = bravo;
        bravoValue.sources = List.of(rootValue);
        bravoValue.persist();

        ValueEntity bravobravoValue = new ValueEntity();
        bravobravoValue.node = bravobravo;
        bravobravoValue.sources = List.of(bravoValue);
        bravobravoValue.persist();

        tm.commit();

        List<Value> found = valueService.getNodeDescendantValues(root.id);

        assertEquals(3,found.size(),"expect to see three entries");
        assertTrue(found.contains(apiMapper.toValue(bravobravoValue, new CycleAvoidingContext())), "missing bravobravo[" + bravobravoValue.id + "]'s value: " + found);
    }

    @Test
    public void getDescendantValues_two_generations() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity root = new JqNode("root");
        root.persist();
        NodeEntity alpha = new JqNode("alpha");
        alpha.sources=List.of(root);
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo");
        bravo.sources=List.of(root);
        bravo.persist();
        NodeEntity bravobravo = new JqNode("bravobravo");
        bravobravo.sources=List.of(root,bravo);
        bravobravo.persist();

        ValueEntity rootValue = new ValueEntity();
        rootValue.node = root;
        rootValue.persist();

        ValueEntity alphaValue = new ValueEntity();
        alphaValue.node = alpha;
        alphaValue.sources = List.of(rootValue);
        alphaValue.persist();

        ValueEntity bravoValue = new ValueEntity();
        bravoValue.node = bravo;
        bravoValue.sources = List.of(rootValue);
        bravoValue.persist();

        ValueEntity bravobravoValue = new ValueEntity();
        bravobravoValue.node = bravobravo;
        bravobravoValue.sources = List.of(bravoValue);
        bravobravoValue.persist();

        tm.commit();

        List<ValueEntity> found = valueService.getDescendantValues(rootValue);
        assertEquals(3,found.size(),"expect to see three entries");
        assertTrue(found.contains(bravobravoValue),"missing bravobravo["+bravobravoValue.id+"]'s value: "+found);
        assertFalse(found.contains(rootValue),"root value should not be in results: "+found);
    }
    @Test
    public void getDirectDescendantValues() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        tm.begin();
        NodeEntity root = new JqNode("root");
        root.persist();
        NodeEntity alpha = new JqNode("alpha");
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo");
        bravo.persist();
        NodeEntity bravobravo = new JqNode("bravobravo");
        bravobravo.persist();

        ValueEntity rootValue = new ValueEntity();
        rootValue.node = root;
        rootValue.persist();

        ValueEntity alphaValue = new ValueEntity();
        alphaValue.node = alpha;
        alphaValue.sources = List.of(rootValue);
        alphaValue.persist();

        ValueEntity bravoValue1 = new ValueEntity();
        bravoValue1.node = bravo;
        bravoValue1.sources = List.of(rootValue);
        bravoValue1.persist();

        ValueEntity bravoValue2 = new ValueEntity();
        bravoValue2.node = bravo;
        bravoValue2.sources = List.of(rootValue);
        bravoValue2.persist();

        ValueEntity bravobravoValue = new ValueEntity();
        bravobravoValue.node = bravobravo;
        bravobravoValue.sources = List.of(bravoValue1);
        bravobravoValue.persist();

        tm.commit();

        List<ValueEntity> found = valueService.getDirectDescendantValues(rootValue,bravo);
        assertEquals(2,found.size(),"expect to see 2 entry: "+found);
        assertFalse(found.contains(bravobravoValue),"should not contain bravobravo["+bravobravoValue.id+"]'s value: "+found);
    }
    @Test
    public void getGroupedValues_fingerprinted() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException
    {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity group = new JqNode("group",".group",rootNode);
        group.persist();
        NodeEntity alpha = new JqNode("alpha",".a",group);
        alpha.persist();
        NodeEntity bravo = new JqNode("bravo",".b",group);
        bravo.persist();
        NodeEntity charlie = new JqNode("charlie",".c",group);
        charlie.persist();
        ValueEntity root1 = new ValueEntity(null,rootNode,JqValues.parse(
            """
            {
              "group": [
                { "a": 1, "b": 1, "c": "oneone"},
                { "a": 1, "b": 2, "c": "onetwo"}
              ]
            }
            """
        ));
        root1.persist();
        ValueEntity group1_0 = new ValueEntity(null,group,root1.data.getField("group").getElement(0));
        group1_0.persist();
        ValueEntity alpha1_0 = new ValueEntity(null,alpha,group1_0.data.getField("a"),List.of(group1_0));
        alpha1_0.persist();
        ValueEntity bravo1_0 = new ValueEntity(null,bravo,group1_0.data.getField("b"),List.of(group1_0));
        bravo1_0.persist();
        ValueEntity charlie1_0 = new ValueEntity(null,charlie,group1_0.data.getField("c"),List.of(group1_0));
        charlie1_0.persist();
        ValueEntity group1_1 = new  ValueEntity(null,group,root1.data.getField("group").getElement(1));
        group1_1.persist();
        ValueEntity alpha1_1 = new ValueEntity(null,alpha,group1_1.data.getField("a"),List.of(group1_1));
        alpha1_1.persist();
        ValueEntity bravo1_1 = new ValueEntity(null,bravo,group1_1.data.getField("b"),List.of(group1_1));
        bravo1_1.persist();
        ValueEntity charlie1_1 = new ValueEntity(null,charlie,group1_1.data.getField("c"),List.of(group1_1));
        charlie1_1.persist();

        ValueEntity root2 = new ValueEntity(null,rootNode,JqValues.parse(
                """
                {
                  "group": [
                    { "a": 2, "b": 1, "c": "twoone"},
                    { "a": 2, "b": 2, "c": "twotwo"}
                  ]
                }
                """
        ));
        root2.persist();
        ValueEntity group2_0 = new ValueEntity(null,group,root2.data.getField("group").getElement(0));
        group2_0.persist();
        ValueEntity alpha2_0 = new ValueEntity(null,alpha,group2_0.data.getField("a"),List.of(group2_0));
        alpha2_0.persist();
        ValueEntity bravo2_0 = new ValueEntity(null,bravo,group2_0.data.getField("b"),List.of(group2_0));
        bravo2_0.persist();
        ValueEntity charlie2_0 = new ValueEntity(null,charlie,group2_0.data.getField("c"),List.of(group2_0));
        charlie2_0.persist();
        ValueEntity group2_1 = new  ValueEntity(null,group,root2.data.getField("group").getElement(1));
        group2_1.persist();
        ValueEntity alpha2_1 = new ValueEntity(null,alpha,group2_1.data.getField("a"),List.of(group2_1));
        alpha2_1.persist();
        ValueEntity bravo2_1 = new ValueEntity(null,bravo,group2_1.data.getField("b"),List.of(group2_1));
        bravo2_1.persist();
        ValueEntity charlie2_1 = new ValueEntity(null,charlie,group2_1.data.getField("c"),List.of(group2_1));
        charlie2_1.persist();
        tm.commit();


        //fetch only b=2
        List<JqValue> found = valueService.getGroupedValues(group.id,null,null,Map.of(bravo.id,bravo1_1.data),alpha.id);
        assertEquals(2,found.size());
        for(int i=0; i<found.size(); i++){
            assertEquals(bravo1_1.data.toString(),found.get(i).getField(bravo.name).toString());
        }
        //b=2 a=1
        found = valueService.getGroupedValues(group.id,null,null,Map.of(bravo.id,bravo1_1.data,alpha.id,alpha1_0.data),alpha.id);
        assertEquals(1,found.size());
        for(int i=0; i<found.size(); i++){
            assertEquals(bravo1_1.data.toString(),found.get(i).getField(bravo.name).toString());
            assertEquals(alpha1_0.data.toString(),found.get(i).getField(alpha.name).toString());
        }

    }

    @Test
    public void getGroupedValues_filtered() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity throughputNode = new JqNode("throughput",".tps");
        throughputNode.sources = List.of(rootNode);
        throughputNode.persist();
        NodeEntity buildIdNode = new JqNode("build_id",".id");
        buildIdNode.sources = List.of(rootNode);
        buildIdNode.persist();

        ValueEntity root1 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 100, "id": 201 }
                """
        ));
        root1.persist();
        ValueEntity t1 = new ValueEntity(null, throughputNode, root1.data.getField("tps"),List.of(root1));
        t1.persist();
        ValueEntity b1 = new ValueEntity(null, buildIdNode, root1.data.getField("id"),List.of(root1));
        b1.persist();
        tm.commit();

        List<JqValue> results = valueService.getGroupedValues(rootNode.id, List.of(throughputNode.id));

        assertEquals(1, results.size(), "expect one row: " + results);
        assertTrue(results.get(0).has("throughput"), "row should have throughput: " + results.get(0));
        assertFalse(results.get(0).has("build_id"), "row should not have build_id when filtered out: " + results.get(0));
    }

    @Test
    public void getGroupedValues_sorted() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException
    {

        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity throughputNode = new JqNode("throughput",".tps");
        throughputNode.sources = List.of(rootNode);
        throughputNode.persist();
        NodeEntity buildIdNode = new JqNode("build_id",".id");
        buildIdNode.sources = List.of(rootNode);
        buildIdNode.persist();

        ValueEntity root1 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 100, "id": 202 }
                """
        ));
        root1.persist();
        ValueEntity throughputv1 = new ValueEntity(null, throughputNode, root1.data.getField("tps"),List.of(root1));
        throughputv1.persist();
        ValueEntity buildv1 = new ValueEntity(null, buildIdNode, root1.data.getField("id"),List.of(root1));
        buildv1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 101, "id": 201 }
                """
                ));
        root2.persist();
        ValueEntity throughputv2 = new ValueEntity(null, throughputNode, root2.data.getField("tps"),List.of(root2));
        throughputv2.persist();
        ValueEntity buildv2 = new ValueEntity(null, buildIdNode, root2.data.getField("id"),List.of(root2));
        buildv2.persist();

        ValueEntity root3 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 102, "id": 200 }
                """
        ));
        root3.persist();
        ValueEntity throughputv3 = new ValueEntity(null, throughputNode, root3.data.getField("tps"),List.of(root3));
        throughputv3.persist();
        ValueEntity buildv3 = new ValueEntity(null, buildIdNode, root3.data.getField("id"),List.of(root3));
        buildv3.persist();
        tm.commit();

        List<JqValue> results = valueService.getGroupedValues(
                rootNode.id,
                null,
                List.of(throughputNode.id, buildIdNode.id),
                null,
                buildIdNode.id
        );

        assertEquals(3, results.size(), "expect 3 rows: " + results);
        // Grouped values may return numeric values as strings depending on DB aggregation
        assertEquals("200", results.get(0).getField("build_id").asText(), "first row should be build_id 200: " + results);
        assertEquals("201", results.get(1).getField("build_id").asText(), "second row should be build_id 201: " + results);
        assertEquals("202", results.get(2).getField("build_id").asText(), "third row should be build_id 202: " + results);
    }

    @Test
    public void getGroupedValues_empty_filterNodeIds_returns_all_nodes() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException
    {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity throughputNode = new JqNode("throughput",".tps",rootNode);
        throughputNode.persist();
        NodeEntity buildNode = new JqNode("build_id",".id",rootNode);
        buildNode.persist();

        ValueEntity root1 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 100, "id": 101 }
                """
        ));
        root1.persist();
        ValueEntity throughputv1 = new ValueEntity(null, throughputNode, root1.data.getField("tps"),List.of(root1));
        throughputv1.persist();
        ValueEntity buildv1 = new ValueEntity(null, buildNode, root1.data.getField("id"),List.of(root1));
        buildv1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 200, "id": 201 }
                """
        ));
        root2.persist();
        ValueEntity throughputv2 = new ValueEntity(null, throughputNode, root2.data.getField("tps"),List.of(root2));
        throughputv2.persist();
        ValueEntity buildv2 = new ValueEntity(null, buildNode, root2.data.getField("id"),List.of(root2));
        buildv2.persist();

        ValueEntity root3 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 300, "id" 301 }
                """
        ));
        root3.persist();
        ValueEntity throughputv3 = new ValueEntity(null, throughputNode, root3.data.getField("tps"),List.of(root3));
        throughputv3.persist();
        ValueEntity buildv3 = new ValueEntity(null, buildNode, root3.data.getField("id"),List.of(root3));
        buildv3.persist();
        tm.commit();

        List<JqValue> results = valueService.getGroupedValues(rootNode.id, List.of());

        assertEquals(3, results.size(), "expect 3 rows: " + results);
        assertTrue(results.get(0).has("throughput"), "row should have throughput: " + results.get(0));
        assertTrue(results.get(0).has("build_id"), "row should have build_id: " + results.get(0));
        assertTrue(results.get(1).has("throughput"), "row should have throughput: " + results.get(1));
        assertTrue(results.get(1).has("build_id"), "row should have build_id: " + results.get(1));
        assertTrue(results.get(2).has("throughput"), "row should have throughput: " + results.get(2));
        assertTrue(results.get(2).has("build_id"), "row should have build_id: " + results.get(2));

    }
    @Test
    public void getGroupedValues_ancestor_value_grouped_filtered() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException
    {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity groupNode = new JqNode("group",".group",rootNode);
        groupNode.persist();
        NodeEntity aNode = new JqNode("a",".a",groupNode);
        aNode.persist();
        NodeEntity bNode = new JqNode("b",".b",groupNode);
        bNode.persist();

        ValueEntity root1 = new ValueEntity(null,rootNode,JqValues.parse(
        """
            {
              "group": [
                { "a" : 1, "b" : 10},
                { "a" : 2, "b" : 2}
              ]
            }
            """
        ));
        root1.persist();
        ValueEntity group1_1 = new ValueEntity(null,groupNode,root1.data.getField("group").getElement(0),List.of(root1));
        group1_1.persist();
        ValueEntity a1_1 = new ValueEntity(null,aNode,group1_1.data.getField("a"),List.of(group1_1));
        a1_1.persist();
        ValueEntity b1_1 = new ValueEntity(null,bNode,group1_1.data.getField("b"),List.of(group1_1));
        b1_1.persist();
        ValueEntity group1_2 = new ValueEntity(null,groupNode,root1.data.getField("group").getElement(1),List.of(root1));
        group1_2.persist();
        ValueEntity a1_2 = new ValueEntity(null,aNode,group1_2.data.getField("a"),List.of(group1_2));
        a1_2.persist();
        ValueEntity b1_2 = new ValueEntity(null,bNode,group1_2.data.getField("b"),List.of(group1_2));
        b1_2.persist();

        ValueEntity root2 = new ValueEntity(null,rootNode,JqValues.parse(
                """
                    {
                      "group": [
                        { "a" : 1, "b" : 2},
                        { "a" : 2, "b" : 3}
                      ]
                    }
                    """
        ));
        root2.persist();
        ValueEntity group2_1 = new ValueEntity(null,groupNode,root2.data.getField("group").getElement(0),List.of(root2));
        group2_1.persist();
        ValueEntity a2_1 = new ValueEntity(null,aNode,group2_1.data.getField("a"),List.of(group2_1));
        a2_1.persist();
        ValueEntity b2_1 = new ValueEntity(null,bNode,group2_1.data.getField("b"),List.of(group2_1));
        b2_1.persist();
        ValueEntity group2_2 = new ValueEntity(null,groupNode,root2.data.getField("group").getElement(1),List.of(root2));
        group2_2.persist();
        ValueEntity a2_2 = new ValueEntity(null,aNode,group2_2.data.getField("a"),List.of(group2_2));
        a2_2.persist();
        ValueEntity b2_2 = new ValueEntity(null,bNode,group2_2.data.getField("b"),List.of(group2_2));
        b2_2.persist();
        tm.commit();
        //ancestor filter
        List<JqValue> results = valueService.getGroupedValues(
                groupNode.id,
                root2.id,
                List.of(bNode.id),
                Map.of(aNode.id,a1_1.data),
                bNode.id
        );
        assertNotNull(results);
        assertEquals(1, results.size());
        JqValue result = results.getFirst();
        assertNotNull(result);
        assertTrue(result.has(bNode.name));
        assertEquals(b2_1.data,result.getField(bNode.name));
        //ancestor not filtered but sorted
        results = valueService.getGroupedValues(
                groupNode.id,
                root1.id,
                List.of(bNode.id),
                Collections.emptyMap(),
                bNode.id
        );
        assertNotNull(results);
        assertEquals(2, results.size());
        result = results.getFirst();
        assertNotNull(result);
        assertTrue(result.has(bNode.name));
        assertEquals(b1_2.data,result.getField(bNode.name));
    }

    @Test
    public void getLabelValues_empty_filterNodeIds_returns_all_nodes() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException
    {
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity();
        group.persist();
        FolderEntity folder = new FolderEntity();
        folder.name = "lv-null-test";
        folder.group = group;
        folder.persist();

        NodeEntity rootNode = group.root;

        NodeEntity throughputNode = new JqNode("throughput",".tps",rootNode);
        throughputNode.persist();
        NodeEntity buildIdNode = new JqNode("build_id",".id",rootNode);
        buildIdNode.persist();

        ValueEntity root1 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 100, "id": 201 }
                """
        ));
        root1.persist();
        ValueEntity t1 = new ValueEntity(null, throughputNode, root1.data.getField("tps"),List.of(root1));
        t1.persist();
        ValueEntity b1 = new ValueEntity(null, buildIdNode, root1.data.getField("id"),List.of(root1));
        b1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqValues.parse(
                """
                { "tps": 200, "id": 202 }
                """
        ));
        root2.persist();
        ValueEntity t2 = new ValueEntity(null, throughputNode, root2.data.getField("tps"),List.of(root2));
        t2.persist();
        ValueEntity b2 = new ValueEntity(null, buildIdNode, root2.data.getField("id"),List.of(root2));
        b2.persist();

        tm.commit();

        List<JqValue> results = valueService.getLabelValues(folder.id, null, null, null);

        assertEquals(2, results.size(), "expect two rows: " + results);
        assertTrue(results.get(0).has("throughput"), "row should have throughput: " + results.get(0));
        assertTrue(results.get(0).has("build_id"), "row should have build_id: " + results.get(0));
        assertTrue(results.get(1).has("throughput"), "row should have throughput: " + results.get(1));
        assertTrue(results.get(1).has("build_id"), "row should have build_id: " + results.get(1));

    }

    // ---- Tests targeting BYTEA column migration edge cases (issue #173) ----

    @Test
    public void getGroupedValues_sorted_by_numeric_values() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        // Verifies that getGroupedValues sorts by numeric value, not lexicographic text.
        // Text sort would produce "10", "2", "20" — numeric sort should give 2, 10, 20.
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity throughputNode = new JqNode("throughput");
        throughputNode.sources = List.of(rootNode);
        throughputNode.persist();
        NodeEntity buildIdNode = new JqNode("build_id");
        buildIdNode.sources = List.of(rootNode);
        buildIdNode.persist();

        // Create 3 uploads with build_id values that differ in text vs numeric order
        ValueEntity root1 = new ValueEntity(null, rootNode, JqString.of("r1"));
        root1.persist();
        ValueEntity t1 = new ValueEntity(null, throughputNode, JqNumber.of(100));
        t1.sources = List.of(root1);
        t1.persist();
        ValueEntity b1 = new ValueEntity(null, buildIdNode, JqNumber.of(10));
        b1.sources = List.of(root1);
        b1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqString.of("r2"));
        root2.persist();
        ValueEntity t2 = new ValueEntity(null, throughputNode, JqNumber.of(200));
        t2.sources = List.of(root2);
        t2.persist();
        ValueEntity b2 = new ValueEntity(null, buildIdNode, JqNumber.of(2));
        b2.sources = List.of(root2);
        b2.persist();

        ValueEntity root3 = new ValueEntity(null, rootNode, JqString.of("r3"));
        root3.persist();
        ValueEntity t3 = new ValueEntity(null, throughputNode, JqNumber.of(300));
        t3.sources = List.of(root3);
        t3.persist();
        ValueEntity b3 = new ValueEntity(null, buildIdNode, JqNumber.of(20));
        b3.sources = List.of(root3);
        b3.persist();
        tm.commit();

        List<JqValue> results = valueService.getGroupedValues(rootNode.id, null, null, buildIdNode.id);

        assertEquals(3, results.size(), "should have 3 grouped results: " + results);
        // Numeric sort: build_id 2 → 10 → 20
        JqObject first = (JqObject) results.get(0);
        JqObject second = (JqObject) results.get(1);
        JqObject third = (JqObject) results.get(2);
        assertEquals(200, first.get("throughput").asDouble(0), "first row should be build_id=2 (throughput=200)");
        assertEquals(100, second.get("throughput").asDouble(0), "second row should be build_id=10 (throughput=100)");
        assertEquals(300, third.get("throughput").asDouble(0), "third row should be build_id=20 (throughput=300)");
    }

    @Test
    public void getGroupedValues_sorted_by_string_values() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        // Verifies that getGroupedValues sorts correctly by string sort keys.
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity valueNode = new JqNode("value");
        valueNode.sources = List.of(rootNode);
        valueNode.persist();
        NodeEntity labelNode = new JqNode("label");
        labelNode.sources = List.of(rootNode);
        labelNode.persist();

        // Insert in non-alphabetical order: gamma, alpha, beta
        ValueEntity root1 = new ValueEntity(null, rootNode, JqString.of("r1"));
        root1.persist();
        ValueEntity v1 = new ValueEntity(null, valueNode, JqNumber.of(1));
        v1.sources = List.of(root1);
        v1.persist();
        ValueEntity l1 = new ValueEntity(null, labelNode, JqString.of("gamma"));
        l1.sources = List.of(root1);
        l1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqString.of("r2"));
        root2.persist();
        ValueEntity v2 = new ValueEntity(null, valueNode, JqNumber.of(2));
        v2.sources = List.of(root2);
        v2.persist();
        ValueEntity l2 = new ValueEntity(null, labelNode, JqString.of("alpha"));
        l2.sources = List.of(root2);
        l2.persist();

        ValueEntity root3 = new ValueEntity(null, rootNode, JqString.of("r3"));
        root3.persist();
        ValueEntity v3 = new ValueEntity(null, valueNode, JqNumber.of(3));
        v3.sources = List.of(root3);
        v3.persist();
        ValueEntity l3 = new ValueEntity(null, labelNode, JqString.of("beta"));
        l3.sources = List.of(root3);
        l3.persist();
        tm.commit();

        List<JqValue> results = valueService.getGroupedValues(rootNode.id, null, null, labelNode.id);

        assertEquals(3, results.size(), "should have 3 grouped results: " + results);
        // String sort: alpha → beta → gamma
        JqObject first = (JqObject) results.get(0);
        JqObject second = (JqObject) results.get(1);
        JqObject third = (JqObject) results.get(2);
        assertEquals(2, first.get("value").asDouble(0), "first row should be label=alpha (value=2)");
        assertEquals(3, second.get("value").asDouble(0), "second row should be label=beta (value=3)");
        assertEquals(1, third.get("value").asDouble(0), "third row should be label=gamma (value=1)");
    }

    @Test
    public void getGroupedValues_with_fingerprint_filter() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        // Verifies that getGroupedValues fingerprint filter works correctly —
        // only rows matching the fingerprint should be returned.
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity throughputNode = new JqNode("throughput");
        throughputNode.sources = List.of(rootNode);
        throughputNode.persist();
        NodeEntity fpNode = new JqNode("env");
        fpNode.sources = List.of(rootNode);
        fpNode.persist();

        // Two uploads with different fingerprints
        ValueEntity root1 = new ValueEntity(null, rootNode, JqString.of("r1"));
        root1.persist();
        ValueEntity t1 = new ValueEntity(null, throughputNode, JqNumber.of(100));
        t1.sources = List.of(root1);
        t1.persist();
        ValueEntity fp1 = new ValueEntity(null, fpNode, JqString.of("prod"));
        fp1.sources = List.of(root1);
        fp1.persist();

        ValueEntity root2 = new ValueEntity(null, rootNode, JqString.of("r2"));
        root2.persist();
        ValueEntity t2 = new ValueEntity(null, throughputNode, JqNumber.of(200));
        t2.sources = List.of(root2);
        t2.persist();
        ValueEntity fp2 = new ValueEntity(null, fpNode, JqString.of("dev"));
        fp2.sources = List.of(root2);
        fp2.persist();

        ValueEntity root3 = new ValueEntity(null, rootNode, JqString.of("r3"));
        root3.persist();
        ValueEntity t3 = new ValueEntity(null, throughputNode, JqNumber.of(300));
        t3.sources = List.of(root3);
        t3.persist();
        ValueEntity fp3 = new ValueEntity(null, fpNode, JqString.of("prod"));
        fp3.sources = List.of(root3);
        fp3.persist();
        tm.commit();

        // Filter for "prod" fingerprint only
        List<JqValue> results = valueService.getGroupedValues(
                rootNode.id, null, Map.of(fpNode.id, JqString.of("prod")), null);

        assertEquals(2, results.size(), "should only return prod rows: " + results);
        for (JqValue row : results) {
            JqObject obj = (JqObject) row;
            assertEquals("prod", obj.get("env").asText(), "all rows should have env=prod: " + obj);
        }
    }

    @Test
    public void findMatchingFingerprint_numeric_domain_ordering() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        // Verifies that findMatchingFingerprint sorts by numeric domain value, not
        // lexicographic text. Text sort of "2","10","20","100","3" would give
        // "10","100","2","20","3" — numeric sort should give 2,3,10,20,100.
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity("fmf_numeric_domain");
        group.persist();
        NodeEntity rootNode = group.root;
        NodeEntity fpNode = new JqNode("fp", ".fp", List.of(rootNode));
        fpNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".range", List.of(rootNode));
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".domain", List.of(rootNode));
        domainNode.persist();

        // Create 5 uploads with numeric domain values that differ in text vs numeric order
        int[] domains = {2, 10, 20, 100, 3};
        ValueEntity[] rootValues = new ValueEntity[domains.length];
        ValueEntity[] rangeValues = new ValueEntity[domains.length];
        ValueEntity[] domainValues = new ValueEntity[domains.length];
        ValueEntity[] fpValues = new ValueEntity[domains.length];

        for (int i = 0; i < domains.length; i++) {
            rootValues[i] = new ValueEntity(null, rootNode, JqString.of("root" + i));
            rootValues[i].persist();
            rangeValues[i] = new ValueEntity(null, rangeNode, JqNumber.of(domains[i] * 10));
            rangeValues[i].sources = List.of(rootValues[i]);
            rangeValues[i].persist();
            domainValues[i] = new ValueEntity(null, domainNode, JqNumber.of(domains[i]));
            domainValues[i].sources = List.of(rootValues[i]);
            domainValues[i].persist();
            fpValues[i] = new ValueEntity(null, fpNode, JqString.of("fp"));
            fpValues[i].sources = List.of(rootValues[i]);
            fpValues[i].persist();
        }
        tm.commit();

        // Get all range values sorted by domain ascending (preceedingValues=true, no pivot limit)
        List<ValueEntity> found = valueService.findMatchingFingerprint(
                rangeNode, rootNode, fpValues[0], domainNode, null, -1, 0, true);

        assertEquals(5, found.size(), "should find all 5 range values: " + found);

        // Verify numeric order: domain 2, 3, 10, 20, 100 → range 20, 30, 100, 200, 1000
        // Use getValueData() to eagerly load lazy data field (avoids LazyInitializationException on SQLite)
        double[] expectedRange = {20, 30, 100, 200, 1000};
        for (int i = 0; i < found.size(); i++) {
            JqValue data = valueService.getValueData(found.get(i).getId());
            Double actual = data != null ? data.tryDouble() : null;
            assertNotNull(actual, "range value should be numeric at index " + i);
            assertEquals(expectedRange[i], actual, 0.01,
                    "wrong order at index " + i + " — likely text sort instead of numeric sort. Found: " + found);
        }
    }

    @Test
    public void native_update_roundtrip_complex_json() throws Exception {
        // Verifies that writing complex JSON data via native SQL (the same path
        // WorkService uses for value updates) and reading it back produces identical data.
        // Tests nested objects, arrays, floats, integers, and strings — the kinds of
        // structures found in real QVSS uploads.
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        // A realistic nested JSON document mimicking QVSS data structure
        JqValue complexData = JqValues.parse("""
                {
                  "env": {"BUILD_ID": 4, "HOST": "mwperf4", "USER": "jenkins"},
                  "config": {"cgroup": {"cpu": "0,2,4,6", "mem_max": "12G"}},
                  "timing": {"start": "2023-03-13T14:01:07Z", "stop": "2023-03-13T14:48:03Z"},
                  "results": {
                    "quarkus-jvm": {
                      "startup": {"timings": [2441, 2452, 2489], "avStartTime": 2460.667},
                      "load": {"throughput": [17415.86, 18415.86, 17990.0], "avThroughput": 17940.553}
                    },
                    "spring-jvm": {
                      "startup": {"timings": [5254, 5261, 5206], "avStartTime": 5240.333},
                      "load": {"throughput": [6916.66, 7303.08, 6204.26], "avThroughput": 6808.0}
                    }
                  }
                }
                """);
        ValueEntity value = new ValueEntity(null, rootNode, complexData);
        value.persist();
        Long valueId = value.id;
        tm.commit();

        // Update the value via native SQL — same pattern as WorkService.execute()
        JqValue updatedData = JqValues.parse("""
                {
                  "env": {"BUILD_ID": 5, "HOST": "mwperf4", "USER": "jenkins"},
                  "config": {"cgroup": {"cpu": "0,2,4,6", "mem_max": "16G"}},
                  "timing": {"start": "2023-03-14T10:00:00Z", "stop": "2023-03-14T10:45:00Z"},
                  "results": {
                    "quarkus-jvm": {
                      "startup": {"timings": [2100, 2150, 2200], "avStartTime": 2150.0},
                      "load": {"throughput": [20000.5, 21000.3, 19500.7], "avThroughput": 20167.167}
                    }
                  }
                }
                """);
        tm.begin();
        em.createNativeQuery("UPDATE value SET data = :data WHERE id = :id")
                .setParameter("data", updatedData.toJsonString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .setParameter("id", valueId)
                .executeUpdate();
        // Evict from 2LC since we updated via native SQL
        em.getEntityManagerFactory().getCache().evict(ValueEntity.class, valueId);
        tm.commit();

        // Read it back and verify the data survived the roundtrip
        tm.begin();
        ValueEntity reloaded = ValueEntity.findById(valueId);
        assertNotNull(reloaded, "value should exist after update");
        assertNotNull(reloaded.data, "data should not be null after update");

        // Verify specific fields survived the native SQL update
        JqValue env = reloaded.data.getField("env");
        assertEquals(5, env.getField("BUILD_ID").asInt(0), "BUILD_ID should be updated to 5");
        assertEquals("mwperf4", env.getField("HOST").asText(), "HOST should be preserved");

        JqValue config = reloaded.data.getField("config");
        assertEquals("16G", config.getField("cgroup").getField("mem_max").asText(), "mem_max should be updated to 16G");

        JqValue results = reloaded.data.getField("results");
        JqValue quarkusStartup = results.getField("quarkus-jvm").getField("startup");
        assertEquals(2150.0, quarkusStartup.getField("avStartTime").asDouble(0), 0.01, "avStartTime should be updated");

        // Array should survive roundtrip
        JqValue timings = quarkusStartup.getField("timings");
        assertEquals(2100, timings.getElement(0).asInt(0), "first timing should be 2100");
        assertEquals(2150, timings.getElement(1).asInt(0), "second timing should be 2150");
        assertEquals(2200, timings.getElement(2).asInt(0), "third timing should be 2200");

        // Verify the spring-jvm key was removed (not in updated data)
        assertTrue(results.getField("spring-jvm").isNull(), "spring-jvm should not exist in updated data");
        tm.commit();
    }

    @Test
    public void getGroupedValues_qvss_sorted_by_build_id() throws Exception {
        // End-to-end test using real QVSS data: imports the node graph from the
        // Horreum-exported nodes.json, uploads 3 real QVSS runs with BUILD_IDs
        // 4, 21, and 62, then verifies getGroupedValues sorts by BUILD_ID numerically
        // (4, 21, 62) — not lexicographically ("21", "4", "62").
        folderService.importFolder(Path.of("src/test/resources/qvss/nodes.json"), false);
        long qvssFolderId = folderService.find("quarkus-spring-boot-comparison").id();

        // Upload 3 runs with BUILD_IDs that differ in text vs numeric sort order
        for (String runFile : List.of("/qvss/15248.json", "/qvss/15769.json", "/qvss/16326.json")) {
            try (InputStream is = getClass().getResourceAsStream(runFile)) {
                JqValue runData = JqValues.parse(is.readAllBytes());
                processingService.awaitIngestion(valueService.createRootValue(qvssFolderId, runData), 60, TimeUnit.SECONDS);
            }
        }

        // Find the root node and build_id node (named "build" in the QVSS node graph —
        // the Horreum variable that maps to the BUILD_ID extractor)
        tm.begin();
        FolderEntity folder = FolderEntity.find("name", "quarkus-spring-boot-comparison").firstResult();
        Long rootNodeId = folder.group.root.id;
        // The "build" node extracts env.BUILD_ID from the transformed dataset
        Long buildNodeId = folder.group.sources.stream()
                .filter(n -> "build".equals(n.name))
                .findFirst()
                .map(n -> n.id)
                .orElse(null);
        tm.commit();

        assertNotNull(buildNodeId, "should find 'build' node in QVSS node graph");

        // Get grouped values sorted by build node
        List<JqValue> results = valueService.getGroupedValues(rootNodeId, null, null, buildNodeId);

        // Each QVSS upload produces 4 datasets (quarkus-jvm, quarkus-native,
        // spring-jvm, spring-native), so 3 uploads × 4 datasets = 12 rows.
        // All datasets within one upload share the same BUILD_ID.
        assertTrue(results.size() >= 3, "should have at least 3 grouped results (one per upload): " + results.size());

        // Verify numeric sort order of BUILD_ID: 4, 21, 62
        // Each row's "build" field should be in ascending numeric order
        Double prevBuildId = null;
        for (int i = 0; i < results.size(); i++) {
            JqObject row = (JqObject) results.get(i);
            if (row.has("build")) {
                double buildId = row.get("build").asDouble(-1);
                if (prevBuildId != null) {
                    assertTrue(buildId >= prevBuildId,
                            "BUILD_ID should be in ascending numeric order at index " + i +
                                    ": prev=" + prevBuildId + " current=" + buildId +
                                    " (text sort would put '4' after '21')");
                }
                prevBuildId = buildId;
            }
        }
        assertNotNull(prevBuildId, "at least one row should have a 'build' field");
    }

    @Test
    public void findMatchingFingerprint_numeric_domain_comparison() throws SystemException, NotSupportedException, HeuristicRollbackException, HeuristicMixedException, RollbackException {
        // Verifies that findMatchingFingerprint domain comparison (GTLT) uses
        // numeric semantics, not text. With pivot domain=20 and preceedingValues=true,
        // should return values with domain <= 20 (i.e., 2, 3, 10, 20) — not text
        // comparison where "3" > "20".
        tm.begin();
        NodeGroupEntity group = new NodeGroupEntity("fmf_numeric_comparison");
        group.persist();
        NodeEntity rootNode = group.root;
        NodeEntity fpNode = new JqNode("fp", ".fp", List.of(rootNode));
        fpNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".range", List.of(rootNode));
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".domain", List.of(rootNode));
        domainNode.persist();

        // Create 5 uploads: domain values 2, 10, 20, 100, 3
        int[] domains = {2, 10, 20, 100, 3};
        ValueEntity[] rootValues = new ValueEntity[domains.length];
        ValueEntity[] rangeValues = new ValueEntity[domains.length];
        ValueEntity[] domainValues = new ValueEntity[domains.length];
        ValueEntity[] fpValues = new ValueEntity[domains.length];

        for (int i = 0; i < domains.length; i++) {
            rootValues[i] = new ValueEntity(null, rootNode, JqString.of("root" + i));
            rootValues[i].persist();
            rangeValues[i] = new ValueEntity(null, rangeNode, JqNumber.of(domains[i] * 10));
            rangeValues[i].sources = List.of(rootValues[i]);
            rangeValues[i].persist();
            domainValues[i] = new ValueEntity(null, domainNode, JqNumber.of(domains[i]));
            domainValues[i].sources = List.of(rootValues[i]);
            domainValues[i].persist();
            fpValues[i] = new ValueEntity(null, fpNode, JqString.of("fp"));
            fpValues[i].sources = List.of(rootValues[i]);
            fpValues[i].persist();
        }
        tm.commit();

        // pivot domain=20, preceedingValues=true → should get domain <= 20: {2, 3, 10, 20}
        // domainValues[2] has domain=20, use it as pivot
        List<ValueEntity> preceding = valueService.findMatchingFingerprint(
                rangeNode, rootNode, fpValues[0], domainNode, domainValues[2], null, -1, 0, true);

        assertEquals(4, preceding.size(),
                "should find 4 values with domain <= 20 (2, 3, 10, 20): " + preceding);

        // Verify ascending numeric order: range 20 (d=2), 30 (d=3), 100 (d=10), 200 (d=20)
        // Use getValueData() to eagerly load lazy data field (avoids LazyInitializationException on SQLite)
        double[] expectedPreceding = {20, 30, 100, 200};
        for (int i = 0; i < preceding.size(); i++) {
            JqValue data = valueService.getValueData(preceding.get(i).getId());
            Double actual = data != null ? data.tryDouble() : null;
            assertNotNull(actual, "range value should be numeric at index " + i);
            assertEquals(expectedPreceding[i], actual, 0.01,
                    "wrong value at index " + i + " in preceding results: " + preceding);
        }

        // pivot domain=10, preceedingValues=false → should get domain >= 10: {10, 20, 100}
        // domainValues[1] has domain=10
        List<ValueEntity> following = valueService.findMatchingFingerprint(
                rangeNode, rootNode, fpValues[0], domainNode, domainValues[1], null, -1, 0, false);

        assertEquals(3, following.size(),
                "should find 3 values with domain >= 10 (10, 20, 100): " + following);

        // Verify ascending numeric order: range 100 (d=10), 200 (d=20), 1000 (d=100)
        double[] expectedFollowing = {100, 200, 1000};
        for (int i = 0; i < following.size(); i++) {
            JqValue data = valueService.getValueData(following.get(i).getId());
            Double actual = data != null ? data.tryDouble() : null;
            assertNotNull(actual, "range value should be numeric at index " + i);
            assertEquals(expectedFollowing[i], actual, 0.01,
                    "wrong value at index " + i + " in following results: " + following);
        }
    }

    @Test
    public void getAlignedValues_uploadOrder_ignoresDomain() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".r", rootNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".d", rootNode);
        domainNode.persist();
        NodeEntity fingerprintNode = new JqNode("fingerprint", ".f", rootNode);
        fingerprintNode.persist();

        // Upload order is deliberately NOT domain order (30, 10, 20).
        // Root payloads exercise each upload-label source: timing.start,
        // env.BUILD_ID, and bare fallback.
        String[] payloads = {
                "{\"timing\":{\"start\":\"2022-01-31T12:44:35Z\"}}",
                "{\"env\":{\"BUILD_ID\":50}}",
                "{}"};
        double[][] uploads = {{30, 1}, {10, 2}, {20, 3}};
        for (int i = 0; i < 3; i++) {
            ValueEntity rootValue = new ValueEntity(null, rootNode, JqValues.parse(payloads[i]));
            rootValue.persist();
            new ValueEntity(null, rangeNode, JqNumber.of(uploads[i][1]), List.of(rootValue)).persist();
            new ValueEntity(null, domainNode, JqNumber.of(uploads[i][0]), List.of(rootValue)).persist();
            new ValueEntity(null, fingerprintNode, JqString.of("fp"), List.of(rootValue)).persist();
        }
        tm.commit();

        List<JqValue> rows = valueService.getAlignedValues(rangeNode.id, 0L, fingerprintNode.id);
        assertEquals(3, rows.size(), "should return one row per upload: " + rows);
        // Upload order preserved: ranges 1, 2, 3 (not domain-sorted)
        String[] expectedLabels = {"22-01-31", "b50", "#3"};
        for (int i = 0; i < 3; i++) {
            JqValue range = rows.get(i).getField("range");
            assertNotNull(range, "row should carry the range value: " + rows.get(i));
            assertEquals(i + 1, range.asDouble(0), 0.01, "wrong range at row " + i);
            // The fixture's fingerprint node is named "fingerprint" with value "fp";
            // getField returns JqNull.NULL (non-null) for missing keys, so an
            // assertNotNull on the value would pass vacuously.
            assertEquals("fp", rows.get(i).getField("fingerprint").asText(),
                    "row should carry the fingerprint value: " + rows.get(i));
            assertTrue(rows.get(i).getField("domain") == null || rows.get(i).getField("domain").isNull(),
                    "upload-ordered rows must not carry a domain field");
            JqValue uploaded = rows.get(i).getField(ValueService.UPLOADED_FIELD);
            assertNotNull(uploaded, "row should carry the upload label: " + rows.get(i));
            assertEquals(expectedLabels[i], uploaded.asText(), "wrong upload label at row " + i);
        }
    }

    @Test
    public void getAlignedValues_numericDomain_sortedNumerically() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".r", rootNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".d", rootNode);
        domainNode.persist();

        // Insert out of numeric order: domain values 9, 10, 2, 100
        double[][] uploads = {{9, 90}, {10, 100}, {2, 20}, {100, 1000}};
        for (double[] upload : uploads) {
            ValueEntity rootValue = new ValueEntity(null, rootNode, JqValues.parse("{}"));
            rootValue.persist();
            new ValueEntity(null, rangeNode, JqNumber.of(upload[1]), List.of(rootValue)).persist();
            new ValueEntity(null, domainNode, JqNumber.of(upload[0]), List.of(rootValue)).persist();
        }
        tm.commit();

        List<JqValue> rows = valueService.getAlignedValues(rangeNode.id, domainNode.id, 0L, null);
        assertEquals(4, rows.size());
        // Must be sorted numerically: 2, 9, 10, 100 (not lexicographically: 10, 100, 2, 9)
        double[] expectedDomains = {2, 9, 10, 100};
        double[] expectedRanges = {20, 90, 100, 1000};
        for (int i = 0; i < 4; i++) {
            assertEquals(expectedDomains[i], rows.get(i).getField("domain").asDouble(0), 0.01,
                    "wrong domain order at row " + i);
            assertEquals(expectedRanges[i], rows.get(i).getField("range").asDouble(0), 0.01,
                    "wrong range at row " + i);
        }
    }

    @Test
    public void getAlignedValues_numericStringDomain_sortedNumerically() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".r", rootNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".d", rootNode);
        domainNode.persist();

        // Domains as JSON strings ("9", not 9): the raw JSON text is quoted
        // ("\"9\""), which never parses as a number -- sorting must go through
        // the parsed value's tryDouble(), not the raw text.
        String[][] uploads = {{"9", "90"}, {"10", "100"}, {"2", "20"}, {"100", "1000"}};
        for (String[] upload : uploads) {
            ValueEntity rootValue = new ValueEntity(null, rootNode, JqValues.parse("{}"));
            rootValue.persist();
            new ValueEntity(null, rangeNode, JqNumber.of(Double.parseDouble(upload[1])), List.of(rootValue)).persist();
            new ValueEntity(null, domainNode, JqString.of(upload[0]), List.of(rootValue)).persist();
        }
        tm.commit();

        List<JqValue> rows = valueService.getAlignedValues(rangeNode.id, domainNode.id, 0L, null);
        assertEquals(4, rows.size());
        // Numeric order even for string domains: 2, 9, 10, 100
        String[] expectedDomains = {"2", "9", "10", "100"};
        double[] expectedRanges = {20, 90, 100, 1000};
        for (int i = 0; i < 4; i++) {
            assertEquals(expectedDomains[i], rows.get(i).getField("domain").asText(),
                    "wrong domain order at row " + i);
            assertEquals(expectedRanges[i], rows.get(i).getField("range").asDouble(0), 0.01,
                    "wrong range at row " + i);
        }
    }

    @Test
    public void getAlignedValues_mixedDomain_numbersSortBeforeStrings() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".r", rootNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("domain", ".d", rootNode);
        domainNode.persist();

        // Mixed domain types: numbers and strings. jq cross-type ordering
        // must place all numbers (numerically) before all non-numbers
        // (lexicographically) -- not leave it to ASCII accident.
        Object[][] uploads = {
                {"ABC", 100.0},
                {1, 1.0},
                {"2", 2.0},
                {10, 10.0}};
        for (Object[] upload : uploads) {
            ValueEntity rootValue = new ValueEntity(null, rootNode, JqValues.parse("{}"));
            rootValue.persist();
            new ValueEntity(null, rangeNode, JqNumber.of((Double) upload[1]), List.of(rootValue)).persist();
            JqValue domain = upload[0] instanceof String s ? JqString.of(s) : JqNumber.of((Integer) upload[0]);
            new ValueEntity(null, domainNode, domain, List.of(rootValue)).persist();
        }
        tm.commit();

        List<JqValue> rows = valueService.getAlignedValues(rangeNode.id, domainNode.id, 0L, null);
        assertEquals(4, rows.size());
        // Numbers first in numeric order (1, 2, 10), then strings ("ABC");
        // asText() of 1.0 is "1", of the string "2" is "2".
        String[] expectedDomains = {"1", "2", "10", "ABC"};
        double[] expectedRanges = {1, 2, 10, 100};
        for (int i = 0; i < 4; i++) {
            assertEquals(expectedDomains[i], rows.get(i).getField("domain").asText(),
                    "wrong domain order at row " + i);
            assertEquals(expectedRanges[i], rows.get(i).getField("range").asDouble(0), 0.01,
                    "wrong range at row " + i);
        }
    }

    @Test
    public void getAlignedValues_multipleValuesPerUpload_picksEarliest() throws HeuristicRollbackException, SystemException, HeuristicMixedException, RollbackException, NotSupportedException {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity rangeNode = new JqNode("range", ".r", rootNode);
        rangeNode.persist();

        // One upload, two range values from the same node (SPLIT-style
        // fan-out). DISTINCT ON / GROUP BY without an order rule would pick
        // an arbitrary one; the contract is earliest (smallest id) wins.
        ValueEntity root = new ValueEntity(null, rootNode, JqValues.parse("{}"));
        root.persist();
        new ValueEntity(null, rangeNode, JqNumber.of(5), List.of(root)).persist();
        new ValueEntity(null, rangeNode, JqNumber.of(9), List.of(root)).persist();
        tm.commit();

        List<JqValue> rows = valueService.getAlignedValues(rangeNode.id, 0L, null);
        assertEquals(1, rows.size(), "one row per upload regardless of value count: " + rows);
        assertEquals(5, rows.get(0).getField("range").asDouble(0), 0.01,
                "earliest value (smallest id) must win the dedup: " + rows.get(0));
    }

    @Test
    public void uploadLabelPrefersTimingOverBuildId() {
        JqValue both = JqValues.parse("{\"timing\":{\"start\":\"2024-04-15T16:10:40Z\"},\"env\":{\"BUILD_ID\":151}}");
        assertEquals("24-04-15", ValueService.uploadLabel(both, 7));
        assertEquals("b151", ValueService.uploadLabel(JqValues.parse("{\"env\":{\"BUILD_ID\":151}}"), 7));
        assertEquals("#7", ValueService.uploadLabel(JqValues.parse("{}"), 7));
        assertEquals("#7", ValueService.uploadLabel(null, 7));
    }

    @Test
    @Tag("postgresql-only") // SQLite uses IDENTITY (EntityIdentityInsertAction), which does not cache on insert
    public void secondLevelCacheServesLazyValueDataWithoutDbRoundTrip() throws Exception {
        Assumptions.assumeFalse(db.isSQLite(), "SQLite uses IDENTITY insert which does not populate 2LC on insert");
        JqValue payload = JqValues.parse("{\"hello\":\"world\",\"n\":42}");
        Long rootId;
        Long childId;

        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity childNode = new JqNode("child", ".hello", rootNode);
        childNode.persist();
        ValueEntity rootVal = valueService.create(new ValueEntity(null, rootNode, payload));
        ValueEntity childVal = valueService.create(new ValueEntity(null, childNode, JqString.of("world"), List.of(rootVal)));
        tm.commit();
        rootId = rootVal.id;
        childId = childVal.id;

        SessionFactory sf = em.getEntityManagerFactory().unwrap(SessionFactory.class);
        Statistics stats = sf.getStatistics();
        boolean prevStats = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            // Tx 2: findMultiple should serve both ValueEntity instances AND their lazy data from 2LC
            stats.clear();
            tm.begin();
            List<ValueEntity> loaded = em.unwrap(Session.class)
                    .findMultiple(ValueEntity.class, List.of(rootId, childId));
            long afterFindSql = stats.getPrepareStatementCount();
            assertTrue(org.hibernate.Hibernate.isPropertyInitialized(loaded.get(0), "data"),
                    "root.data should be initialized directly from 2LC (HHH-20773)");
            assertTrue(org.hibernate.Hibernate.isPropertyInitialized(loaded.get(1), "data"),
                    "child.data should be initialized directly from 2LC (HHH-20773)");
            assertEquals(2, loaded.size());
            assertEquals(payload, loaded.get(0).data);
            long afterRootDataSql = stats.getPrepareStatementCount();
            assertEquals(JqString.of("world"), loaded.get(1).data);
            long afterChildDataSql = stats.getPrepareStatementCount();
            assertEquals(1, loaded.get(1).sources.size());
            tm.commit();
            assertTrue(stats.getSecondLevelCacheHitCount() > 0, "Expected 2LC hits");
            assertEquals(0, afterRootDataSql - afterFindSql, "Expected zero SQL for root.data");
            assertEquals(0, afterChildDataSql - afterRootDataSql, "Expected zero SQL for child.data");

            // Tx 3: a JPQL query without lazy data must NOT overwrite the complete 2LC entry (minimal_puts=true)
            tm.begin();
            em.createQuery("SELECT v FROM value v LEFT JOIN FETCH v.sources WHERE v.id = :id", ValueEntity.class)
                    .setParameter("id", rootId)
                    .getSingleResult();
            tm.commit();

            // Tx 4: 2LC must still serve lazy data (and cached sources) with zero SQL statements
            stats.clear();
            tm.begin();
            ValueEntity reloaded = em.unwrap(Session.class)
                    .findMultiple(ValueEntity.class, List.of(rootId)).getFirst();
            assertTrue(org.hibernate.Hibernate.isPropertyInitialized(reloaded, "data"),
                    "root.data must remain cached after JPQL load");
            assertEquals(payload, reloaded.data);
            tm.commit();
            assertEquals(0, stats.getPrepareStatementCount(),
                    "Expected minimal_puts=true to protect cached lazy data from JPQL overwrite");
        } finally {
            stats.setStatisticsEnabled(prevStats);
        }
    }

    @Test
    public void nullifyEphemeralDataEvictsOnlyNullifiedIdsFromCache() throws Exception {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity midNode = new JqNode("mid", ".mid", rootNode);
        midNode.persist();
        NodeEntity leafNode = new JqNode("leaf", ".x", midNode);
        leafNode.persist();

        ValueEntity root1 = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{\"mid\":{\"x\":1}}")));
        ValueEntity mid1 = valueService.create(new ValueEntity(null, midNode, JqValues.parse("{\"x\":1}"), List.of(root1)));
        ValueEntity leaf1 = valueService.create(new ValueEntity(null, leafNode, JqNumber.of(1), List.of(mid1)));

        ValueEntity root2 = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{\"mid\":{\"x\":2}}")));
        ValueEntity mid2 = valueService.create(new ValueEntity(null, midNode, JqValues.parse("{\"x\":2}"), List.of(root2)));
        tm.commit();

        // Prime 2LC on backends using IDENTITY insert (SQLite) where insert does not populate 2LC
        tm.begin();
        em.unwrap(Session.class).findMultiple(ValueEntity.class, List.of(root1.id, mid1.id, leaf1.id, root2.id, mid2.id));
        tm.commit();

        jakarta.persistence.Cache cache = em.getEntityManagerFactory().getCache();
        assertTrue(cache.contains(ValueEntity.class, mid1.id));
        assertTrue(cache.contains(ValueEntity.class, root2.id));
        assertTrue(cache.contains(ValueEntity.class, mid2.id));

        int nullified = valueService.nullifyEphemeralData(root1.id);
        assertEquals(1, nullified, "Only mid1 should be nullified");

        // mid1 must be evicted (and read back null data), while concurrent run 2 remains cached
        assertFalse(cache.contains(ValueEntity.class, mid1.id), "Nullified mid1 must be evicted from 2LC");
        assertTrue(cache.contains(ValueEntity.class, root2.id), "In-flight root2 must stay in 2LC");
        assertTrue(cache.contains(ValueEntity.class, mid2.id), "In-flight mid2 must stay in 2LC");
        assertTrue(cache.contains(ValueEntity.class, leaf1.id), "Non-ephemeral leaf1 must stay in 2LC");
        assertNull(valueService.getValueData(mid1.id), "mid1 data should now be null in DB");
    }

    @Test
    public void evictCompletedUploadCacheEvictsRootGroupByAndLeavesWhileKeepingAnalysisWarm() throws Exception {
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("dataset", ".ds", rootNode);
        datasetNode.persist();
        NodeEntity leafNode = new JqNode("pcp", ".pcp", datasetNode);
        leafNode.persist();
        NodeEntity fpLabelNode = new JqNode("env", ".env", datasetNode);
        fpLabelNode.persist();
        FingerprintNode fpNode = new FingerprintNode("fp", "", List.of(fpLabelNode));
        fpNode.persist();
        NodeEntity rangeNode = new JqNode("score", ".score", datasetNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("ts", ".ts", datasetNode);
        domainNode.persist();
        RelativeDifference rdNode = new RelativeDifference("rd", "");
        rdNode.setNodes(fpNode, datasetNode, rangeNode, domainNode);
        rdNode.persist();

        // Upload 1 (completed)
        ValueEntity root1 = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{\"ds\":{\"score\":10}}")));
        ValueEntity dataset1 = valueService.create(new ValueEntity(null, datasetNode, JqValues.parse("{\"score\":10}"), List.of(root1)));
        ValueEntity leaf1 = valueService.create(new ValueEntity(null, leafNode, JqValues.parse("[1,2,3]"), List.of(dataset1)));
        ValueEntity fpLabel1 = valueService.create(new ValueEntity(null, fpLabelNode, JqString.of("prod"), List.of(dataset1)));
        ValueEntity fp1 = valueService.create(new ValueEntity(null, fpNode, JqValues.parse("{\"env\":\"prod\"}"), List.of(fpLabel1)));
        ValueEntity range1 = valueService.create(new ValueEntity(null, rangeNode, JqNumber.of(10), List.of(dataset1)));
        ValueEntity domain1 = valueService.create(new ValueEntity(null, domainNode, JqNumber.of(1000), List.of(dataset1)));
        ValueEntity rd1 = valueService.create(new ValueEntity(null, rdNode, JqValues.parse("{\"change\":false}"), List.of(fp1, dataset1, range1, domain1)));

        // Upload 2 (concurrent in-flight)
        ValueEntity root2 = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{\"ds\":{\"score\":20}}")));
        ValueEntity dataset2 = valueService.create(new ValueEntity(null, datasetNode, JqValues.parse("{\"score\":20}"), List.of(root2)));
        ValueEntity leaf2 = valueService.create(new ValueEntity(null, leafNode, JqValues.parse("[4,5,6]"), List.of(dataset2)));
        tm.commit();

        // Prime 2LC on backends using IDENTITY insert (SQLite)
        tm.begin();
        em.unwrap(Session.class).findMultiple(ValueEntity.class, List.of(
                root1.id, dataset1.id, leaf1.id, fpLabel1.id, fp1.id, range1.id, domain1.id, rd1.id,
                root2.id, dataset2.id, leaf2.id));
        tm.commit();

        org.hibernate.Cache hibernateCache = em.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getCache();
        String sourcesRole = ValueEntity.class.getName() + ".sources";
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, root1.id));
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, dataset1.id));
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, leaf1.id));
        assertTrue(hibernateCache.containsCollection(sourcesRole, leaf1.id));

        int evicted = valueService.evictCompletedUploadCache(root1.id);
        assertEquals(3, evicted, "Expected root1, dataset1 (groupBy idx=1), and leaf1 to be evicted");

        // Completed upload's root, groupBy dataset, and non-analysis leaf must be evicted from entity & collection 2LC
        assertFalse(hibernateCache.containsEntity(ValueEntity.class, root1.id), "Completed root1 must be evicted");
        assertFalse(hibernateCache.containsEntity(ValueEntity.class, dataset1.id), "Completed groupBy dataset1 must be evicted");
        assertFalse(hibernateCache.containsEntity(ValueEntity.class, leaf1.id), "Completed non-analysis leaf1 must be evicted");
        assertFalse(hibernateCache.containsCollection(sourcesRole, dataset1.id), "dataset1.sources must be evicted");
        assertFalse(hibernateCache.containsCollection(sourcesRole, leaf1.id), "leaf1.sources must be evicted");

        // Analysis nodes and their range/domain/fingerprint sources must remain warm in 2LC
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, fpLabel1.id), "fp source fpLabel1 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, fp1.id), "fp1 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, range1.id), "range1 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, domain1.id), "domain1 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, rd1.id), "rd1 must stay cached");

        // Concurrent in-flight upload 2 must remain untouched in 2LC
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, root2.id), "In-flight root2 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, dataset2.id), "In-flight dataset2 must stay cached");
        assertTrue(hibernateCache.containsEntity(ValueEntity.class, leaf2.id), "In-flight leaf2 must stay cached");

        // DB payloads remain intact and reload cleanly on cache miss
        assertEquals(JqValues.parse("{\"ds\":{\"score\":10}}"), valueService.getValueData(root1.id));
        assertEquals(JqValues.parse("{\"score\":10}"), valueService.getValueData(dataset1.id));
        assertEquals(JqValues.parse("[1,2,3]"), valueService.getValueData(leaf1.id));

        // nullifyEphemeralData must nullify groupBy dataset1 (edge idx=1 of rd, with non-analysis
        // children) while protecting fpLabel1, fp1, range1 (idx=2), domain1 (idx=3), rd1, and leaf1
        int nullified = valueService.nullifyEphemeralData(root1.id);
        assertEquals(1, nullified, "Only intermediate groupBy dataset1 should be nullified");
        assertNull(valueService.getValueData(dataset1.id), "groupBy dataset1 should be nullified");
        assertNotNull(valueService.getValueData(root1.id), "root1 must remain intact");
        assertNotNull(valueService.getValueData(leaf1.id), "leaf1 must remain intact");
        assertNotNull(valueService.getValueData(fpLabel1.id), "fp source fpLabel1 must remain intact");
        assertNotNull(valueService.getValueData(fp1.id), "fp1 must remain intact");
        assertNotNull(valueService.getValueData(range1.id), "range1 must remain intact");
        assertNotNull(valueService.getValueData(domain1.id), "domain1 must remain intact");
        assertNotNull(valueService.getValueData(rd1.id), "rd1 must remain intact");
    }

    @Test
    public void getRangeValueForDistinctDomainValues_adaptiveRangeFirstMultiHopFingerprint() throws Exception {
        // Build a DAG where fingerprint sits deeper below dataset (groupBy) than rangeNode,
        // exercising the adaptive range-first SQL path on both PostgreSQL and SQLite.
        tm.begin();
        NodeEntity rootNode = new RootNode();
        rootNode.persist();
        NodeEntity datasetNode = new JqNode("dataset", ".ds", rootNode);
        datasetNode.persist();
        NodeEntity rangeNode = new JqNode("metric", ".metric", datasetNode);
        rangeNode.persist();
        NodeEntity domainNode = new JqNode("ts", ".ts", datasetNode);
        domainNode.persist();
        NodeEntity fpMid1 = new JqNode("fpMid1", ".meta", datasetNode);
        fpMid1.persist();
        NodeEntity fpMid2 = new JqNode("fpMid2", ".env", fpMid1);
        fpMid2.persist();
        FingerprintNode fpNode = new FingerprintNode("fp", "", List.of(fpMid2));
        fpNode.persist();

        JqValue fpProd = JqValues.parse("{\"env\":\"prod\"}");
        JqValue fpStaging = JqValues.parse("{\"env\":\"staging\"}");

        // Helper records: (ts, metric, fp) — includes two datasets at ts=20, a staging dataset
        // at ts=25 (must be filtered out), and a prod dataset at ts=35 without any metric value.
        long[][] prodSpecs = {
                {10, 100},
                {20, 200},
                {20, 250},
                {30, 300},
                {40, 400}
        };
        for (long[] spec : prodSpecs) {
            ValueEntity r = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{}")));
            ValueEntity ds = valueService.create(new ValueEntity(null, datasetNode, null, List.of(r)));
            valueService.create(new ValueEntity(null, rangeNode, JqNumber.of(spec[1]), List.of(ds)));
            valueService.create(new ValueEntity(null, domainNode, JqNumber.of(spec[0]), List.of(ds)));
            ValueEntity m1 = valueService.create(new ValueEntity(null, fpMid1, JqValues.parse("{}"), List.of(ds)));
            ValueEntity m2 = valueService.create(new ValueEntity(null, fpMid2, JqString.of("prod"), List.of(m1)));
            valueService.create(new ValueEntity(null, fpNode, fpProd, List.of(m2)));
        }

        // Different fingerprint at ts=25 (must not appear in prod window)
        ValueEntity rStage = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{}")));
        ValueEntity dsStage = valueService.create(new ValueEntity(null, datasetNode, null, List.of(rStage)));
        valueService.create(new ValueEntity(null, rangeNode, JqNumber.of(999), List.of(dsStage)));
        valueService.create(new ValueEntity(null, domainNode, JqNumber.of(25), List.of(dsStage)));
        ValueEntity m1Stage = valueService.create(new ValueEntity(null, fpMid1, JqValues.parse("{}"), List.of(dsStage)));
        ValueEntity m2Stage = valueService.create(new ValueEntity(null, fpMid2, JqString.of("staging"), List.of(m1Stage)));
        valueService.create(new ValueEntity(null, fpNode, fpStaging, List.of(m2Stage)));

        // Prod dataset at ts=35 with no rangeNode value (must not appear)
        ValueEntity rNoRange = valueService.create(new ValueEntity(null, rootNode, JqValues.parse("{}")));
        ValueEntity dsNoRange = valueService.create(new ValueEntity(null, datasetNode, null, List.of(rNoRange)));
        valueService.create(new ValueEntity(null, domainNode, JqNumber.of(35), List.of(dsNoRange)));
        ValueEntity m1NoRange = valueService.create(new ValueEntity(null, fpMid1, JqValues.parse("{}"), List.of(dsNoRange)));
        ValueEntity m2NoRange = valueService.create(new ValueEntity(null, fpMid2, JqString.of("prod"), List.of(m1NoRange)));
        valueService.create(new ValueEntity(null, fpNode, fpProd, List.of(m2NoRange)));
        tm.commit();

        tm.begin();
        HashedLists<JqValue, ValueService.GroupRangeValue> window =
                valueService.getRangeValueForDistinctDomainValues(
                        rangeNode.id, domainNode.id, JqNumber.of(30),
                        fpNode.id, fpProd, datasetNode.id, 1, 1);
        assertEquals(List.of(JqNumber.of(20), JqNumber.of(30), JqNumber.of(40)),
                new ArrayList<>(window.keys()),
                "Window before=1, after=1 around 30 should contain [20, 30, 40]");
        Set<Long> valsAt20 = window.get(JqNumber.of(20)).stream()
                .map(grv -> grv.rangeValue().longValue())
                .collect(Collectors.toSet());
        assertEquals(Set.of(200L, 250L), valsAt20, "Both range values at domain 20 must be aggregated");
        assertEquals(300L, window.get(JqNumber.of(30)).getFirst().rangeValue().longValue());
        assertEquals(400L, window.get(JqNumber.of(40)).getFirst().rangeValue().longValue());

        HashedLists<JqValue, ValueService.GroupRangeValue> full =
                valueService.getRangeValueForDistinctDomainValues(
                        rangeNode.id, domainNode.id, JqNumber.of(30),
                        fpNode.id, fpProd, datasetNode.id, 10, 10);
        assertEquals(List.of(JqNumber.of(10), JqNumber.of(20), JqNumber.of(30), JqNumber.of(40)),
                new ArrayList<>(full.keys()),
                "Full prod series should exclude staging (25) and missing-range (35)");
        tm.commit();
    }

}
