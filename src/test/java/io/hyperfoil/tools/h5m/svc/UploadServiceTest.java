package io.hyperfoil.tools.h5m.svc;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import io.hyperfoil.tools.h5m.FreshDb;
import io.hyperfoil.tools.h5m.api.Upload;
import io.hyperfoil.tools.h5m.api.UploadSource;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.UploadEntity;
import io.hyperfoil.tools.h5m.entity.node.JqNode;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
public class UploadServiceTest extends FreshDb {

    @Inject
    TransactionManager tm;

    @Inject
    FolderService folderService;

    @Inject
    ValueService valueService;

    @Inject
    UploadService uploadService;

    @Inject
    ProcessingService processingService;

    private long folder(String name) throws Exception {
        tm.begin();
        long id = folderService.create(name).id();
        tm.commit();
        return id;
    }

    private long upload(long folderId, String json) {
        return valueService.createRootValue(folderId, JqValues.parse(json));
    }

    @Test
    public void upload_record_created_with_root_value() throws Exception {
        long folderId = folder("upload-created");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        Upload found = uploadService.get(uploadId);
        assertEquals(uploadId, found.id(), "upload id is the root value id");
        assertEquals(folderId, found.folderId());
        assertNotNull(found.uploadedAt());
        assertTrue(found.tags().isEmpty());
        assertNull(found.comment());
    }

    @Test
    public void provenance_is_recorded() throws Exception {
        long folderId = folder("upload-provenance");
        long uploadId = valueService.createRootValue(folderId, JqValues.parse("{\"key\": \"k1\"}"),
                UploadSource.FILE, "run-42.json", 1234L);

        Upload found = uploadService.get(uploadId);
        assertEquals(UploadSource.FILE, found.source());
        assertEquals("run-42.json", found.sourceRef());
        assertEquals(1234L, found.size());
    }

    @Test
    public void uploads_from_the_test_suite_are_marked_as_such() throws Exception {
        long folderId = folder("upload-test-provenance");
        Upload found = uploadService.get(upload(folderId, "{\"key\": \"k1\"}"));
        assertEquals(UploadSource.TEST, found.source(), "every upload declares a source");
        assertNull(found.sourceRef(), "the overload cannot see which test is calling");
        assertNull(found.size());
    }

    @Test
    public void get_unknown_upload_is_not_found() {
        assertThrows(NotFoundException.class, () -> uploadService.get(-1L));
    }

    @Test
    public void add_tags_is_idempotent_and_sorted() throws Exception {
        long folderId = folder("tag-add");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        assertEquals(List.of("baseline", "release"),
                uploadService.addTags(uploadId, Set.of("release", "baseline")).tags());
        // adding an existing tag changes nothing
        assertEquals(List.of("baseline", "release"),
                uploadService.addTags(uploadId, Set.of("release")).tags());
        assertEquals(List.of("baseline", "nightly", "release"),
                uploadService.addTags(uploadId, Set.of("nightly")).tags());
        assertEquals(List.of("baseline", "nightly", "release"), uploadService.get(uploadId).tags());
    }

    @Test
    public void tags_are_trimmed() throws Exception {
        long folderId = folder("tag-trim");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");
        assertEquals(List.of("release"), uploadService.addTags(uploadId, Set.of("  release  ")).tags());
    }

    @Test
    public void blank_and_oversized_tags_are_rejected() throws Exception {
        long folderId = folder("tag-invalid");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        assertThrows(BadRequestException.class, () -> uploadService.addTags(uploadId, Set.of("   ")));
        assertThrows(BadRequestException.class, () -> uploadService.addTags(uploadId,
                Set.of("x".repeat(UploadEntity.MAX_TAG_LENGTH + 1))));
        assertTrue(uploadService.get(uploadId).tags().isEmpty(), "a rejected add leaves no tags behind");
    }

    @Test
    public void set_tags_replaces_the_whole_set() throws Exception {
        long folderId = folder("tag-set");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        uploadService.addTags(uploadId, Set.of("a", "b", "c"));
        assertEquals(List.of("b", "d"), uploadService.setTags(uploadId, Set.of("d", "b")).tags());
        assertEquals(List.of("b", "d"), uploadService.get(uploadId).tags());
        assertEquals(List.of(), uploadService.setTags(uploadId, Set.of()).tags());
    }

    @Test
    public void remove_tag_tolerates_a_missing_tag() throws Exception {
        long folderId = folder("tag-remove");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        uploadService.addTags(uploadId, Set.of("a", "b"));
        assertEquals(List.of("b"), uploadService.removeTag(uploadId, "a").tags());
        assertEquals(List.of("b"), uploadService.removeTag(uploadId, "not-there").tags());
    }

    @Test
    public void distinct_tags_and_lookup_are_scoped_to_the_folder() throws Exception {
        long folderA = folder("tag-scope-a");
        long folderB = folder("tag-scope-b");
        long a1 = upload(folderA, "{\"key\": \"a1\"}");
        long a2 = upload(folderA, "{\"key\": \"a2\"}");
        long b1 = upload(folderB, "{\"key\": \"b1\"}");

        uploadService.addTags(a1, Set.of("release", "shared"));
        uploadService.addTags(a2, Set.of("shared"));
        uploadService.addTags(b1, Set.of("other", "shared"));

        assertEquals(List.of("release", "shared"), uploadService.distinctTags(folderA));
        assertEquals(List.of("other", "shared"), uploadService.distinctTags(folderB));

        assertEquals(List.of(a1, a2), uploadService.uploadIdsWithTag(folderA, "shared"));
        assertEquals(List.of(a1), uploadService.uploadIdsWithTag(folderA, "release"));
        assertEquals(List.of(), uploadService.uploadIdsWithTag(folderA, "other"));
    }

    @Test
    public void tags_by_upload_batches_and_omits_untagged() throws Exception {
        long folderId = folder("tag-batch");
        long tagged = upload(folderId, "{\"key\": \"k1\"}");
        long untagged = upload(folderId, "{\"key\": \"k2\"}");
        uploadService.addTags(tagged, Set.of("b", "a"));

        var byUpload = uploadService.tagsByUpload(List.of(tagged, untagged));
        assertEquals(List.of("a", "b"), byUpload.get(tagged));
        assertNull(byUpload.get(untagged));
        assertEquals(Map.of(), uploadService.tagsByUpload(List.of()));
    }

    @Test
    public void comment_is_set_updated_and_cleared() throws Exception {
        long folderId = folder("comment");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        assertEquals("outlier, network blip", uploadService.setComment(uploadId, "outlier, network blip").comment());
        assertEquals("rerun pending", uploadService.setComment(uploadId, "  rerun pending  ").comment());
        assertNull(uploadService.setComment(uploadId, null).comment());
        assertNull(uploadService.setComment(uploadId, "   ").comment(), "a blank comment clears it");
    }

    @Test
    public void aligned_rows_carry_tags() throws Exception {
        tm.begin();
        long folderId = folderService.create("aligned-tags").id();
        FolderEntity folder = folderService.read(folderId);
        JqNode node = new JqNode("extract", ".key", folder.group.root);
        node.group = folder.group;
        node.persist();
        long nodeId = node.id;
        tm.commit();

        long tagged = upload(folderId, "{\"key\": 1}");
        processingService.awaitIngestion(tagged, 30, TimeUnit.SECONDS);
        long untagged = upload(folderId, "{\"key\": 2}");
        processingService.awaitIngestion(untagged, 30, TimeUnit.SECONDS);

        uploadService.addTags(tagged, Set.of("release", "baseline"));

        List<JqValue> rows = valueService.getAlignedValues(nodeId, folderId, null);
        assertEquals(2, rows.size());
        for (JqValue row : rows) {
            JqValue tags = row.getField(ValueService.TAGS_FIELD);
            assertNotNull(tags, "every row carries the tags field");
            long rootId = row.getField(ValueService.ROOT_FIELD).longValue();
            if (rootId == tagged) {
                assertEquals(List.of("baseline", "release"),
                        tags.asList().stream().map(JqValue::asText).toList());
            } else {
                assertTrue(tags.asList().isEmpty(), "untagged upload gets an empty array");
            }
        }
    }

    @Test
    public void deleting_a_folder_removes_its_upload_rows() throws Exception {
        long folderId = folder("upload-delete-folder");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");
        uploadService.addTags(uploadId, Set.of("release"));
        assertEquals(1, countRows("upload"));
        assertEquals(1, countRows("upload_tag"));

        folderService.delete(folderId);

        assertEquals(0, countRows("upload"), "no orphaned upload rows");
        assertEquals(0, countRows("upload_tag"), "no orphaned tag rows");
        assertEquals(0, countRows("value"));
    }

    @Test
    public void purging_values_removes_upload_rows() throws Exception {
        long folderId = folder("upload-purge");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");
        uploadService.addTags(uploadId, Set.of("release"));

        valueService.purgeValues();

        assertEquals(0, countRows("upload"));
        assertEquals(0, countRows("upload_tag"));
        assertEquals(0, countRows("value"));
    }

    @Test
    public void upload_row_shares_the_root_value_id() throws Exception {
        long folderId = folder("upload-shared-pk");
        long uploadId = upload(folderId, "{\"key\": \"k1\"}");

        tm.begin();
        UploadEntity entity = UploadEntity.findById(uploadId);
        assertNotNull(entity);
        assertEquals(uploadId, entity.value.id, "the upload and its root value share a primary key");
        tm.commit();
    }
}
