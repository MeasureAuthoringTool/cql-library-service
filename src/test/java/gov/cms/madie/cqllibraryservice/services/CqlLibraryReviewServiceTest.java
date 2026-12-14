package gov.cms.madie.cqllibraryservice.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import gov.cms.madie.cqllibraryservice.dto.LibraryListDTO;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.exceptions.PermissionDeniedException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryReviewRepository;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.Comment;
import gov.cms.madie.models.common.OwnershipType;
import gov.cms.madie.models.common.ReviewStatus;
import gov.cms.madie.models.library.CqlLibraryReview;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

@ExtendWith(MockitoExtension.class)
class CqlLibraryReviewServiceTest {

  private static final String USERNAME = "test.user";
  private static final String ACCESS_TOKEN = "token";

  @Mock private CqlLibraryReviewRepository cqlLibraryReviewRepository;

  @Mock private ActionLogService actionLogService;

  @Mock private CqlLibraryService cqlLibraryService;

  @Mock private CqlLibraryAccessControlService cqlLibraryAccessControlService;

  @Mock private UserNameService userNameService;
  @Mock private MongoTemplate mongoTemplate;

  @InjectMocks private CqlLibraryReviewService cqlLibraryReviewService;

  @Captor private ArgumentCaptor<CqlLibraryReview> reviewCaptor;

  private CqlLibraryReview review;

  @Test
  void reviewNoteReceiptsAreScopedToUserAndReadyEvent() {
    Instant stamp = Instant.parse("2026-12-02T00:00:00Z");
    review.setMarkedForReviewAt(stamp);
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(review));
    cqlLibraryReviewService.markReviewNoteRead("lib-1", stamp, USERNAME);
    ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
    ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
    verify(mongoTemplate).upsert(query.capture(), update.capture(), eq("reviewNoteReadReceipts"));
    assertEquals(
        "library:review-1:" + stamp.toEpochMilli() + ":" + USERNAME,
        query.getValue().getQueryObject().get("_id"));
    assertNotNull(
        ((Document) update.getValue().getUpdateObject().get("$setOnInsert")).get("readAt"));
    when(mongoTemplate.exists(any(Query.class), eq("reviewNoteReadReceipts")))
        .thenReturn(true, false);
    org.junit.jupiter.api.Assertions.assertTrue(
        cqlLibraryReviewService.isReviewNoteRead("lib-1", stamp, USERNAME));
    org.junit.jupiter.api.Assertions.assertFalse(
        cqlLibraryReviewService.isReviewNoteRead("lib-1", stamp, "another-reader"));
    verify(cqlLibraryReviewRepository, never()).save(any());
  }

  @Test
  void staleOrMissingReviewNoteCannotBeMarkedRead() {
    Instant stamp = Instant.parse("2026-12-02T00:00:00Z");
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(review));
    assertThrows(
        ResourceNotFoundException.class,
        () -> cqlLibraryReviewService.markReviewNoteRead("lib-1", stamp, USERNAME));
    review.setMarkedForReviewAt(stamp.plusSeconds(1));
    assertThrows(
        ResourceNotFoundException.class,
        () -> cqlLibraryReviewService.markReviewNoteRead("lib-1", stamp, USERNAME));
    verify(mongoTemplate, never()).upsert(any(Query.class), any(Update.class), anyString());
  }

  @Test
  void marksOnlyRequestedLiveEntriesReadWithoutReplacingTheReview() {
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(true);
    String id = "507f1f77bcf86cd799439011";
    cqlLibraryReviewService.markCommentsRead("lib-1", List.of(id, "reply"), USERNAME);
    ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);
    ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
    verify(mongoTemplate, times(2))
        .updateFirst(queries.capture(), updates.capture(), eq(CqlLibraryReview.class));
    assertEquals(new Document("libraryId", "lib-1"), queries.getValue().getQueryObject());
    List<Update> writes = updates.getAllValues();
    assertEquals(
        Set.of("comments.$[entry].readBy"),
        ((Document) writes.get(0).getUpdateObject().get("$addToSet")).keySet());
    Comment.ReadStatus receipt =
        (Comment.ReadStatus)
            ((Document) writes.get(0).getUpdateObject().get("$addToSet"))
                .get("comments.$[entry].readBy");
    assertEquals(USERNAME, receipt.getHarpId());
    assertNotNull(receipt.getReadAt());
    Document expectedFilter =
        new Document("entry._id", new Document("$in", List.of(new ObjectId(id), "reply")))
            .append("entry.content", new Document("$ne", null))
            .append("entry.readBy.harpId", new Document("$ne", USERNAME));
    assertEquals(expectedFilter, writes.get(0).getArrayFilters().get(0).asDocument());
    assertEquals(expectedFilter, writes.get(1).getArrayFilters().get(1).asDocument());
    assertEquals(
        new Document("thread.replies", new Document("$type", 4)),
        writes.get(1).getArrayFilters().get(0).asDocument());
    verify(cqlLibraryReviewRepository, never()).save(any());
  }

  @Test
  void cannotMarkCommentsOnMissingReviewRead() {
    assertThrows(
        ResourceNotFoundException.class,
        () -> cqlLibraryReviewService.markCommentsRead("missing", List.of("comment"), USERNAME));
    verify(mongoTemplate, never())
        .updateFirst(any(Query.class), any(Update.class), eq(CqlLibraryReview.class));
  }

  @Test
  void ordinaryEditsCannotOverwriteStoredReadReceipts() {
    Comment.ReadStatus receipt =
        Comment.ReadStatus.builder().harpId("reader").readAt(Instant.now()).build();
    Comment reply =
        Comment.builder()
            .id("reply")
            .harpId(USERNAME)
            .content("reply")
            .readBy(Set.of(receipt))
            .build();
    Comment parent =
        Comment.builder()
            .id("parent")
            .harpId(USERNAME)
            .content("comment")
            .readBy(Set.of(receipt))
            .replies(List.of(reply))
            .build();
    review.setComments(List.of(parent));
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(review));
    when(cqlLibraryReviewRepository.save(any()))
        .thenAnswer(invocation -> invocation.getArgument(0));
    CqlLibraryReview payload =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    parent.toBuilder()
                        .content("edit")
                        .readBy(Set.of())
                        .replies(
                            List.of(
                                reply.toBuilder().content("edit reply").readBy(Set.of()).build()))
                        .build()))
            .build();
    CqlLibraryReview saved = cqlLibraryReviewService.updateReview("lib-1", payload, USERNAME);
    assertEquals(Set.of(receipt), saved.getComments().get(0).getReadBy());
    assertEquals(Set.of(receipt), saved.getComments().get(0).getReplies().get(0).getReadBy());
  }

  @BeforeEach
  void setUp() {
    // Resolving display names is covered by ReviewDisplayNameServiceTest; here it
    // just has to hand the review back untouched.
    lenient()
        .when(userNameService.getDisplayName(any()))
        .thenAnswer(invocation -> invocation.getArgument(0));
    lenient()
        .when(userNameService.getCommentAuthorDisplayName(any()))
        .thenAnswer(invocation -> invocation.getArgument(0));

    review =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("Looks good").build()))
            .reviewers(List.of(USERNAME))
            .build();
  }

  @Test
  void createReviewSucceedsWhenNoneExists() {
    CqlLibraryReview persisted =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("Looks good").build()))
            .build();
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class))).thenReturn(persisted);

    CqlLibraryReview result = cqlLibraryReviewService.createReview(review, USERNAME);

    assertEquals("review-1", result.getId());
    verify(cqlLibraryReviewRepository).save(reviewCaptor.capture());
    assertNull(reviewCaptor.getValue().getId(), "id should be cleared before save");
    verify(actionLogService, times(1))
        .logAction("lib-1", ActionType.READY_FOR_REVIEW, USERNAME, "actionLog");
  }

  @Test
  void createReviewStampsReadyForReviewUser() {
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    cqlLibraryReviewService.createReview(review, USERNAME);

    verify(cqlLibraryReviewRepository).save(reviewCaptor.capture());
    assertEquals(USERNAME, reviewCaptor.getValue().getMarkedForReviewBy());
    assertNotNull(reviewCaptor.getValue().getMarkedForReviewAt());
  }

  @Test
  void createReviewIgnoresClientSuppliedMarkedForReviewStamp() {
    review.setStatus(ReviewStatus.IN_PROGRESS);
    review.setMarkedForReviewBy("someone.else");
    review.setMarkedForReviewAt(Instant.parse("2000-01-01T00:00:00Z"));
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    cqlLibraryReviewService.createReview(review, USERNAME);

    verify(cqlLibraryReviewRepository).save(reviewCaptor.capture());
    // Created straight into IN_PROGRESS, so there is no ready-for-review stamp.
    assertNull(reviewCaptor.getValue().getMarkedForReviewBy());
    assertNull(reviewCaptor.getValue().getMarkedForReviewAt());
  }

  @Test
  void updateReviewStampsReadyForReviewUserOnFirstTransition() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.NOT_READY_FOR_REVIEW)
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder().status(ReviewStatus.READY_FOR_REVIEW).build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(USERNAME, result.getMarkedForReviewBy());
    assertNotNull(result.getMarkedForReviewAt());
  }

  @Test
  void updateReviewKeepsOriginalStampWhenMovingThroughReviewStatuses() {
    Instant originallyReadyAt = Instant.parse("2026-08-12T09:00:00Z");
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .markedForReviewBy("original.user")
            .markedForReviewAt(originallyReadyAt)
            .build();
    CqlLibraryReview update = CqlLibraryReview.builder().status(ReviewStatus.IN_PROGRESS).build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals("original.user", result.getMarkedForReviewBy());
    assertEquals(originallyReadyAt, result.getMarkedForReviewAt());
  }

  @Test
  void updateReviewClearsStampWhenMarkedNotReadyForReview() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .markedForReviewBy("original.user")
            .markedForReviewAt(Instant.parse("2026-08-12T09:00:00Z"))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder().status(ReviewStatus.NOT_READY_FOR_REVIEW).build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertNull(result.getMarkedForReviewBy());
    assertNull(result.getMarkedForReviewAt());
  }

  @Test
  void createReviewSavesTheHarpIdButReturnsTheDisplayName() {
    List<String> markedForReviewByWhenSaved = new ArrayList<>();
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(
            invocation -> {
              CqlLibraryReview toSave = invocation.getArgument(0);
              markedForReviewByWhenSaved.add(toSave.getMarkedForReviewBy());
              return toSave;
            });
    when(userNameService.getDisplayName(USERNAME)).thenReturn("Test User");

    CqlLibraryReview result = cqlLibraryReviewService.createReview(review, USERNAME);

    assertEquals(List.of(USERNAME), markedForReviewByWhenSaved);
    assertEquals("Test User", result.getMarkedForReviewBy());
  }

  @Test
  void updateReviewReturnsTheDisplayNameOfWhoMarkedItForReview() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .markedForReviewBy(USERNAME)
            .comments(List.of())
            .build();
    // a comment-only save sends back the display name it was given; it is not stored
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.READY_FOR_REVIEW)
            .markedForReviewBy("Test User")
            .comments(List.of(Comment.builder().content("new").build()))
            .build();
    List<String> markedForReviewByWhenSaved = new ArrayList<>();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(
            invocation -> {
              CqlLibraryReview toSave = invocation.getArgument(0);
              markedForReviewByWhenSaved.add(toSave.getMarkedForReviewBy());
              return toSave;
            });
    when(userNameService.getDisplayName(USERNAME)).thenReturn("Test User");

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(List.of(USERNAME), markedForReviewByWhenSaved);
    assertEquals("Test User", result.getMarkedForReviewBy());
  }

  @Test
  void createReviewThrowsWhenReviewAlreadyExists() {
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(true);

    assertThrows(
        GeneralConflictException.class,
        () -> cqlLibraryReviewService.createReview(review, USERNAME));

    verify(cqlLibraryReviewRepository, never()).save(any(CqlLibraryReview.class));
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString());
  }

  @Test
  void updateReviewSucceedsWhenReviewExists() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.NOT_READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().id("c1").harpId(USERNAME).content("old").build()))
            .build();

    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().id("c1").content("updated").build()))
            .librarySetId("set-1")
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals("review-1", result.getId());
    assertEquals(ReviewStatus.READY_FOR_REVIEW, result.getStatus());
    assertEquals(1, result.getComments().size());
    assertEquals("updated", result.getComments().get(0).getContent());
    assertEquals("set-1", result.getLibrarySetId());
    verify(actionLogService, times(1))
        .logAction("lib-1", ActionType.READY_FOR_REVIEW, USERNAME, "actionLog");
  }

  @Test
  void updateReviewKeepsExistingLibrarySetIdWhenNotProvided() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.NOT_READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("old").build()))
            .build();

    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("updated").build()))
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals("set-1", result.getLibrarySetId());
  }

  @Test
  void updateReviewThrowsWhenReviewNotFound() {
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.empty());

    assertThrows(
        ResourceNotFoundException.class,
        () -> cqlLibraryReviewService.updateReview("lib-1", review, USERNAME));

    verify(cqlLibraryReviewRepository, never()).save(any(CqlLibraryReview.class));
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString());
  }

  @Test
  void updateReviewLogsNotReadyForReviewWhenToggledOff() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("old").build()))
            .build();

    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.NOT_READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().content("needs work").build()))
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    verify(actionLogService, times(1))
        .logAction("lib-1", ActionType.NOT_READY_FOR_REVIEW, USERNAME, "actionLog");
  }

  @Test
  void updateReviewLogsTheEventMatchingTheNewStatus() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.IN_PROGRESS)
            .comments(List.of(Comment.builder().content("reviewing").build()))
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview saved = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(ReviewStatus.IN_PROGRESS, saved.getStatus());
    verify(actionLogService, times(1))
        .logAction("lib-1", ActionType.REVIEW_IN_PROGRESS, USERNAME, "actionLog");
  }

  @Test
  void updateReviewSavesReviewersAndKeepsStatusWhenNoneIsSent() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.COMPLETE)
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(Comment.builder().content("assigned").build()))
            .reviewers(List.of("jane", "john"))
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview saved = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);
    assertEquals(List.of("jane", "john"), saved.getReviewers());
    assertEquals(ReviewStatus.COMPLETE, saved.getStatus());
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString());
  }

  @Test
  void updateReviewDoesNotLogWhenStatusUnchanged() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .harpId(USERNAME)
                        .content("original comment")
                        .build()))
            .build();

    // Same status, only the comment changes.
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().id("c1").content("updated comment").build()))
            .build();

    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(1, result.getComments().size());
    assertEquals("updated comment", result.getComments().get(0).getContent());
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString());
  }

  @Test
  void getReviewByLibraryIdSucceeds() {
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(review));

    CqlLibraryReview result = cqlLibraryReviewService.getReviewByLibraryId("lib-1");

    assertEquals("review-1", result.getId());
  }

  @Test
  void getReviewByLibraryIdThrowsWhenNotFound() {
    when(cqlLibraryReviewRepository.findByLibraryId(anyString())).thenReturn(Optional.empty());

    assertThrows(
        ResourceNotFoundException.class,
        () -> cqlLibraryReviewService.getReviewByLibraryId("lib-1"));
  }

  @Test
  void getReviewsByLibrarySetIdReturnsAllReviews() {
    CqlLibraryReview other =
        CqlLibraryReview.builder().id("review-2").libraryId("lib-2").librarySetId("set-1").build();
    when(cqlLibraryReviewRepository.findAllByLibrarySetId("set-1"))
        .thenReturn(List.of(review, other));

    List<CqlLibraryReview> results = cqlLibraryReviewService.getReviewsByLibrarySetId("set-1");

    assertEquals(2, results.size());
    verify(cqlLibraryReviewRepository, times(1)).findAllByLibrarySetId("set-1");
  }

  @Test
  void getLibrariesInReviewVerifiesAccessAndDelegatesWithReviewMap() {
    CqlLibraryReview inProgress =
        CqlLibraryReview.builder()
            .id("review-2")
            .libraryId("lib-2")
            .librarySetId("set-2")
            .status(ReviewStatus.IN_PROGRESS)
            .build();
    CqlLibraryReview complete =
        CqlLibraryReview.builder()
            .id("review-3")
            .libraryId("lib-3")
            .librarySetId("set-3")
            .status(ReviewStatus.COMPLETE)
            .build();
    when(cqlLibraryReviewRepository.findAllByStatusIn(
            List.of(
                ReviewStatus.READY_FOR_REVIEW, ReviewStatus.IN_PROGRESS, ReviewStatus.COMPLETE)))
        .thenReturn(List.of(review, inProgress, complete));

    LibraryListDTO dto =
        LibraryListDTO.builder().id("lib-1").librarySetId("set-1").reviewStatus("Ready").build();
    ArgumentCaptor<Map<String, CqlLibraryReview>> mapCaptor = ArgumentCaptor.forClass(Map.class);
    when(cqlLibraryService.getReviewLibraries(mapCaptor.capture())).thenReturn(List.of(dto));

    List<LibraryListDTO> results =
        cqlLibraryReviewService.getLibrariesInReview(USERNAME, ACCESS_TOKEN, OwnershipType.ALL);

    assertEquals(1, results.size());
    assertEquals("lib-1", results.get(0).getId());
    // reviewer access is enforced before any data is gathered
    verify(cqlLibraryAccessControlService, times(1)).verifyReviewerAccess(USERNAME, ACCESS_TOKEN);
    // review documents are collapsed into an id -> review map for the library service
    Map<String, CqlLibraryReview> reviewByLibraryId = mapCaptor.getValue();
    assertEquals(3, reviewByLibraryId.size());
    assertEquals(ReviewStatus.READY_FOR_REVIEW, reviewByLibraryId.get("lib-1").getStatus());
    assertEquals(ReviewStatus.IN_PROGRESS, reviewByLibraryId.get("lib-2").getStatus());
    assertEquals(ReviewStatus.COMPLETE, reviewByLibraryId.get("lib-3").getStatus());
  }

  @Test
  void getLibrariesInReviewThrowsWhenNotReviewer() {
    doThrow(new PermissionDeniedException("CQL Library Reviews", "all", USERNAME))
        .when(cqlLibraryAccessControlService)
        .verifyReviewerAccess(USERNAME, ACCESS_TOKEN);

    assertThrows(
        PermissionDeniedException.class,
        () ->
            cqlLibraryReviewService.getLibrariesInReview(
                USERNAME, ACCESS_TOKEN, OwnershipType.ALL));

    // no review data is read and nothing is delegated when access is denied
    verify(cqlLibraryReviewRepository, never()).findAllByStatusIn(any());
    verify(cqlLibraryService, never()).getReviewLibraries(any());
  }

  @Test
  void getAllReadyForReviewForOwnedReviews() {
    CqlLibraryReview other =
        CqlLibraryReview.builder()
            .id("review-2")
            .libraryId("lib-2")
            .librarySetId("set-2")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .reviewers(List.of(USERNAME))
            .build();
    when(cqlLibraryReviewRepository.findAllByStatusInAndReviewersContaining(
            List.of(ReviewStatus.READY_FOR_REVIEW, ReviewStatus.IN_PROGRESS), USERNAME))
        .thenReturn(List.of(review, other));

    LibraryListDTO dto =
        LibraryListDTO.builder().id("lib-1").librarySetId("set-1").reviewStatus("Ready").build();
    ArgumentCaptor<Map<String, CqlLibraryReview>> mapCaptor = ArgumentCaptor.forClass(Map.class);
    when(cqlLibraryService.getReviewLibraries(mapCaptor.capture())).thenReturn(List.of(dto));

    List<LibraryListDTO> results =
        cqlLibraryReviewService.getLibrariesInReview(USERNAME, ACCESS_TOKEN, OwnershipType.OWNED);

    assertEquals(1, results.size());
    assertEquals("lib-1", results.get(0).getId());
    // reviewer access is enforced before any data is gathered
    verify(cqlLibraryAccessControlService, times(1)).verifyReviewerAccess(USERNAME, ACCESS_TOKEN);
    // review documents are collapsed into an id -> review map for the library service
    Map<String, CqlLibraryReview> reviewByLibraryId = mapCaptor.getValue();
    assertEquals(2, reviewByLibraryId.size());
    assertEquals(ReviewStatus.READY_FOR_REVIEW, reviewByLibraryId.get("lib-1").getStatus());
    assertEquals(ReviewStatus.READY_FOR_REVIEW, reviewByLibraryId.get("lib-2").getStatus());
  }

  @Test
  void getLibrariesInReviewFiltersOutNullLibraryIds() {
    CqlLibraryReview missingLibraryId =
        CqlLibraryReview.builder()
            .id("review-missing")
            .librarySetId("set-1")
            .status(ReviewStatus.IN_PROGRESS)
            .build();
    CqlLibraryReview valid =
        CqlLibraryReview.builder()
            .id("review-2")
            .libraryId("lib-2")
            .librarySetId("set-2")
            .status(ReviewStatus.IN_PROGRESS)
            .build();

    when(cqlLibraryReviewRepository.findAllByStatusIn(
            List.of(
                ReviewStatus.READY_FOR_REVIEW, ReviewStatus.IN_PROGRESS, ReviewStatus.COMPLETE)))
        .thenReturn(List.of(missingLibraryId, valid));

    ArgumentCaptor<Map<String, CqlLibraryReview>> mapCaptor = ArgumentCaptor.forClass(Map.class);
    when(cqlLibraryService.getReviewLibraries(mapCaptor.capture()))
        .thenReturn(List.of(new LibraryListDTO()));

    cqlLibraryReviewService.getLibrariesInReview(USERNAME, ACCESS_TOKEN, OwnershipType.ALL);

    Map<String, CqlLibraryReview> reviewByLibraryId = mapCaptor.getValue();
    assertEquals(1, reviewByLibraryId.size());
    assertEquals(ReviewStatus.IN_PROGRESS, reviewByLibraryId.get("lib-2").getStatus());
  }

  @Test
  void getLibrariesInReviewPreservesFirstStatusWhenDuplicateLibraryIdsExist() {
    CqlLibraryReview first =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-dup")
            .librarySetId("set-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .build();
    CqlLibraryReview duplicate =
        CqlLibraryReview.builder()
            .id("review-2")
            .libraryId("lib-dup")
            .librarySetId("set-2")
            .status(ReviewStatus.COMPLETE)
            .build();

    when(cqlLibraryReviewRepository.findAllByStatusIn(
            List.of(
                ReviewStatus.READY_FOR_REVIEW, ReviewStatus.IN_PROGRESS, ReviewStatus.COMPLETE)))
        .thenReturn(List.of(first, duplicate));

    ArgumentCaptor<Map<String, CqlLibraryReview>> mapCaptor = ArgumentCaptor.forClass(Map.class);
    when(cqlLibraryService.getReviewLibraries(mapCaptor.capture()))
        .thenReturn(List.of(new LibraryListDTO()));

    cqlLibraryReviewService.getLibrariesInReview(USERNAME, ACCESS_TOKEN, OwnershipType.ALL);

    assertEquals(ReviewStatus.READY_FOR_REVIEW, mapCaptor.getValue().get("lib-dup").getStatus());
  }

  @Test
  void createReviewAssignsIdsToCommentsWithoutOne() {
    review.setComments(
        List.of(
            Comment.builder().content("no id yet").build(),
            Comment.builder().id("c-existing").content("already has one").build()));
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.createReview(review, USERNAME);

    assertNotNull(
        result.getComments().get(0).getId(), "embedded comments need a service-assigned id");
    assertEquals("c-existing", result.getComments().get(1).getId());
  }

  @Test
  void updateReviewAssignsIdsOnlyToCommentsWithoutOne() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .comments(List.of(Comment.builder().id("c1").harpId(USERNAME).content("kept").build()))
            .status(ReviewStatus.READY_FOR_REVIEW)
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder().id("c1").content("kept").build(),
                    Comment.builder().content("new").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals("c1", result.getComments().get(0).getId());
    assertNotNull(result.getComments().get(1).getId());
  }

  @Test
  void updateReviewLogsAddedEditedAndDeletedCommentsAgainstTheLibrary() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder().harpId(USERNAME).id("c1").content("old text").build(),
                    Comment.builder().harpId(USERNAME).id("c2").content("to be removed").build(),
                    Comment.builder().harpId(USERNAME).id("c3").content("untouched").build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder().harpId(USERNAME).id("c1").content("new text").build(),
                    Comment.builder().harpId(USERNAME).id("c3").content("untouched").build(),
                    Comment.builder().content("brand new").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    String newCommentId = result.getComments().get(2).getId();
    assertNotNull(newCommentId);
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_ADDED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: " + newCommentId);
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_EDITED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: c1");
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: c2");
    // the untouched comment is not logged, and nothing lands in library history
    verify(actionLogService, never())
        .logAction(
            anyString(),
            any(ActionType.class),
            anyString(),
            anyString(),
            eq("relatedCommentId: c3"));
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), eq("actionLog"));
  }

  @Test
  void updateReviewDoesNotLogCommentsThatDidNotChange() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(Comment.builder().id("c1").content("same").build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .reviewers(List.of("someone"))
            .comments(List.of(Comment.builder().id("c1").content("same").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    verify(actionLogService, never())
        .logAction(
            anyString(), any(ActionType.class), anyString(), eq("libraryReviewActionLog"), any());
  }

  @Test
  void updateReviewKeepsStoredCommentsWhenNoneAreSent() {
    Comment stored = Comment.builder().id("c1").content("keep me").build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of(stored))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder().status(ReviewStatus.NOT_READY_FOR_REVIEW).build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview saved = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(List.of(stored), saved.getComments());
    verify(actionLogService, never())
        .logAction(anyString(), eq(ActionType.COMMENT_DELETED), anyString(), anyString(), any());
  }

  @Test
  void createReviewLogsCommentsItIsCreatedWith() {
    review.setComments(List.of(Comment.builder().content("first").build()));
    when(cqlLibraryReviewRepository.existsByLibraryId("lib-1")).thenReturn(false);
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(
            invocation -> {
              CqlLibraryReview toSave = invocation.getArgument(0);
              toSave.setId("review-1");
              return toSave;
            });

    CqlLibraryReview result = cqlLibraryReviewService.createReview(review, USERNAME);

    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_ADDED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: " + result.getComments().get(0).getId());
  }

  @Test
  void updateReviewAssignsIdsToNewReplies() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder()
                        .harpId(USERNAME)
                        .id("c1")
                        .content("parent")
                        .replies(
                            List.of(
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r1")
                                    .content("kept")
                                    .build()))
                        .build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .content("parent")
                        .replies(
                            List.of(
                                Comment.builder().harpId(USERNAME).id("r1").content("kept").build(),
                                Comment.builder().content("new").build()))
                        .build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    List<Comment> replies = result.getComments().get(0).getReplies();
    assertEquals("r1", replies.get(0).getId());
    assertNotNull(replies.get(1).getId(), "a reply needs an id to be edited or deleted");
  }

  @Test
  void updateReviewLogsAddedEditedAndDeletedRepliesWithTheirParent() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .content("parent")
                        .replies(
                            List.of(
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r1")
                                    .content("old text")
                                    .build(),
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r2")
                                    .content("to be removed")
                                    .build(),
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r3")
                                    .content("untouched")
                                    .build()))
                        .build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .content("parent")
                        .replies(
                            List.of(
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r1")
                                    .content("new text")
                                    .build(),
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r3")
                                    .content("untouched")
                                    .build(),
                                Comment.builder().content("brand new").build()))
                        .build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    String newReplyId = result.getComments().get(0).getReplies().get(2).getId();
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_ADDED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: " + newReplyId,
            "parentCommentId: c1");
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_EDITED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: r1",
            "parentCommentId: c1");
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: r2",
            "parentCommentId: c1");
    verify(actionLogService, never())
        .logAction(
            anyString(),
            any(ActionType.class),
            anyString(),
            anyString(),
            eq("relatedCommentId: r3"),
            anyString());
    // adding a reply is not an edit of the comment it replies to
    verify(actionLogService, never())
        .logAction(
            anyString(),
            any(ActionType.class),
            anyString(),
            anyString(),
            eq("relatedCommentId: c1"));
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), eq("actionLog"));
  }

  @Test
  void updateReviewLogsOnlyTheCommentWhenACommentWithRepliesIsDeleted() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder()
                        .harpId(USERNAME)
                        .id("c1")
                        .content("parent")
                        .replies(
                            List.of(
                                Comment.builder()
                                    .harpId(USERNAME)
                                    .id("r1")
                                    .content("reply")
                                    .build()))
                        .build()))
            .build();
    CqlLibraryReview update = CqlLibraryReview.builder().comments(List.of()).build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: c1");
    verify(actionLogService, times(1))
        .logAction(anyString(), any(ActionType.class), anyString(), anyString(), any());
    assertNull(result.getComments().get(0).getContent());
    assertEquals("reply", result.getComments().get(0).getReplies().get(0).getContent());
  }

  @Test
  void updateReviewPreservesRepliesAndLogsDeletionForNullContent() {
    Comment reply = Comment.builder().id("r1").harpId("other").content("reply").build();
    Instant createdAt = Instant.parse("2026-09-15T11:33:00Z");
    Comment parent =
        Comment.builder()
            .id("c1")
            .harpId(USERNAME)
            .authorName("old name")
            .createdAt(createdAt)
            .content("parent")
            .edited(true)
            .replies(List.of(reply))
            .build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(parent)).build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(parent.toBuilder().content(null).replies(List.of()).build()))
            .build();
    when(userNameService.getCommentAuthorDisplayName(USERNAME)).thenReturn("Test User");
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    Comment deleted =
        cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments().get(0);

    assertNull(deleted.getContent());
    assertEquals(false, deleted.isEdited());
    assertEquals("Test User", deleted.getAuthorName());
    assertEquals(createdAt, deleted.getCreatedAt());
    assertEquals(List.of(reply), deleted.getReplies());
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: c1");
    verify(actionLogService, never())
        .logAction(anyString(), eq(ActionType.COMMENT_EDITED), anyString(), anyString(), any());
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), eq("actionLog"));
  }

  @Test
  void updateReviewDoesNotRestoreDeletedTextAndStillAllowsReplyChanges() {
    Comment reply = Comment.builder().id("r1").harpId(USERNAME).content("old reply").build();
    Comment deleted =
        Comment.builder()
            .id("c1")
            .harpId(USERNAME)
            .authorName("Test User")
            .content(null)
            .replies(List.of(reply))
            .build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(deleted)).build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    deleted.toBuilder()
                        .content("stale original")
                        .replies(List.of(reply.toBuilder().content("updated reply").build()))
                        .build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    Comment result =
        cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments().get(0);

    assertNull(result.getContent());
    assertEquals("Test User", result.getAuthorName());
    assertEquals("updated reply", result.getReplies().get(0).getContent());
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_EDITED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: r1",
            "parentCommentId: c1");
    verify(actionLogService, never())
        .logAction(
            anyString(),
            any(ActionType.class),
            anyString(),
            anyString(),
            eq("relatedCommentId: c1"));
  }

  @Test
  void updateReviewDoesNotDeleteAnotherUsersCommentWithNullContent() {
    Comment reply = Comment.builder().id("r1").harpId(USERNAME).content("reply").build();
    Comment parent =
        Comment.builder()
            .id("c1")
            .harpId("other")
            .content("parent")
            .replies(List.of(reply))
            .build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(parent)).build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(parent.toBuilder().content(null).build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    assertEquals(
        parent,
        cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments().get(0));
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString(), any());
  }

  @Test
  void updateReviewRetainsPlaceholderWhenTheLastReplyIsRemoved() {
    Comment reply = Comment.builder().id("r1").harpId(USERNAME).content("reply").build();
    Comment deleted =
        Comment.builder().id("c1").harpId(USERNAME).content(null).replies(List.of(reply)).build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(deleted)).build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(deleted.toBuilder().replies(List.of()).build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    Comment result =
        cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments().get(0);

    assertNull(result.getContent());
    assertEquals(List.of(), result.getReplies());
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: r1",
            "parentCommentId: c1");
    verify(actionLogService, never())
        .logAction(
            anyString(),
            any(ActionType.class),
            anyString(),
            anyString(),
            eq("relatedCommentId: c1"));
  }

  @Test
  void updateReviewRetainsOmittedPlaceholderWithoutLoggingAnotherDeletion() {
    Comment reply = Comment.builder().id("r1").harpId("other").content("reply").build();
    Comment deleted =
        Comment.builder().id("c1").harpId(USERNAME).content(null).replies(List.of(reply)).build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(deleted)).build();
    CqlLibraryReview update = CqlLibraryReview.builder().comments(List.of()).build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    assertEquals(
        List.of(deleted),
        cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments());
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString(), any());
  }

  @Test
  void updateReviewRemovesNullContentCommentWithoutReplies() {
    Comment parent = Comment.builder().id("c1").harpId(USERNAME).content("parent").build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder().libraryId("lib-1").comments(List.of(parent)).build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(parent.toBuilder().content(null).build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    assertEquals(
        List.of(), cqlLibraryReviewService.updateReview("lib-1", update, USERNAME).getComments());
    verify(actionLogService)
        .logAction(
            "lib-1",
            ActionType.COMMENT_DELETED,
            USERNAME,
            "libraryReviewActionLog",
            "relatedCommentId: c1");
    verify(userNameService, never()).getCommentAuthorDisplayName(any());
  }

  @Test
  void updateReviewKeepsAnotherUsersCommentLeftOutOfAnOutdatedUpdate() {
    Comment theirs = Comment.builder().id("c2").harpId("other.user").content("theirs").build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder().id("c1").harpId(USERNAME).content("mine").build(), theirs))
            .build();
    // built from a copy loaded before the other user commented
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder().id("c1").harpId(USERNAME).content("mine").build(),
                    Comment.builder().content("new").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(
        List.of("mine", "theirs", "new"),
        result.getComments().stream().map(Comment::getContent).toList());
    verify(actionLogService, never())
        .logAction(
            anyString(),
            eq(ActionType.COMMENT_DELETED),
            anyString(),
            anyString(),
            eq("relatedCommentId: c2"));
  }

  @Test
  void updateReviewIgnoresChangesToAnotherUsersComment() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder().id("c2").harpId("other.user").content("original").build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(Comment.builder().id("c2").harpId(USERNAME).content("changed").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    Comment saved = result.getComments().get(0);
    assertEquals("original", saved.getContent());
    assertEquals("other.user", saved.getHarpId());
    verify(actionLogService, never())
        .logAction(anyString(), any(ActionType.class), anyString(), anyString(), any());
  }

  @Test
  void updateReviewKeepsAnotherUsersReplyLeftOutOfAnOutdatedUpdate() {
    Comment theirReply =
        Comment.builder().id("r1").harpId("other.user").content("their reply").build();
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .harpId("other.user")
                        .content("parent")
                        .replies(List.of(theirReply))
                        .build()))
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(
                    Comment.builder()
                        .id("c1")
                        .harpId("other.user")
                        .content("parent")
                        .replies(List.of(Comment.builder().content("my reply").build()))
                        .build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    List<Comment> replies = result.getComments().get(0).getReplies();
    assertEquals(
        List.of("their reply", "my reply"), replies.stream().map(Comment::getContent).toList());
    assertEquals(USERNAME, replies.get(1).getHarpId());
  }

  @Test
  void updateReviewDropsACommentThatWasDeletedMeanwhile() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(List.of())
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(
                List.of(Comment.builder().id("gone").harpId(USERNAME).content("deleted").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(List.of(), result.getComments());
  }

  @Test
  void updateReviewStampsNewCommentsWithTheCallersHarpId() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .build();
    CqlLibraryReview update =
        CqlLibraryReview.builder()
            .comments(List.of(Comment.builder().harpId("someone.else").content("new").build()))
            .build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(USERNAME, result.getComments().get(0).getHarpId());
  }

  @Test
  void updateReviewLetsTheAuthorDeleteAnOlderCommentWithoutAHarpId() {
    CqlLibraryReview existing =
        CqlLibraryReview.builder()
            .id("review-1")
            .libraryId("lib-1")
            .status(ReviewStatus.READY_FOR_REVIEW)
            .comments(
                List.of(
                    Comment.builder().id("c1").authorName(USERNAME).content("mine").build(),
                    Comment.builder().id("c2").authorName("Other User").content("theirs").build()))
            .build();
    CqlLibraryReview update = CqlLibraryReview.builder().comments(List.of()).build();
    when(cqlLibraryReviewRepository.findByLibraryId("lib-1")).thenReturn(Optional.of(existing));
    when(cqlLibraryReviewRepository.save(any(CqlLibraryReview.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    CqlLibraryReview result = cqlLibraryReviewService.updateReview("lib-1", update, USERNAME);

    assertEquals(List.of("c2"), result.getComments().stream().map(Comment::getId).toList());
  }
}
