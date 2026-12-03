package com.sahmhoot.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.sahmhoot.quiz.exception.BusinessException;
import com.sahmhoot.quiz.exception.ErrorCode;
import com.sahmhoot.quiz.dto.AnswerProgressResponse;
import com.sahmhoot.quiz.dto.QuizResultResponse;
import com.sahmhoot.quiz.dto.StartQuizRequest;
import com.sahmhoot.quiz.dto.StartQuizResponse;
import com.sahmhoot.quiz.dto.SubmitAnswerRequest;
import com.sahmhoot.quiz.schedule.AnswerTaskScheduler;
import com.sahmhoot.room.service.RoomPresenceService;
import com.sahmhoot.quiz.dto.message.QuestionOpenedMessage;
import com.sahmhoot.quiz.dto.message.QuestionClosedMessage;
import com.sahmhoot.quiz.dto.message.QuizCanceledMessage;
import com.sahmhoot.quiz.dto.message.QuizMessage;
import com.sahmhoot.quiz.dto.message.RoomWaitingMessage;
import com.sahmhoot.quiz.dto.message.AnswerProgressMessage;
import com.sahmhoot.quiz.event.QuizStateChangedEvent;
import com.sahmhoot.quiz.lock.RoomLockManager;
import com.sahmhoot.quiz.entity.QuizRun;
import com.sahmhoot.quiz.entity.QuizRunStatus;
import com.sahmhoot.quiz.entity.RunChoice;
import com.sahmhoot.quiz.entity.RunQuestion;
import com.sahmhoot.quiz.entity.RunQuestionStatus;
import com.sahmhoot.quiz.repository.AnswerRepository;
import com.sahmhoot.quiz.repository.QuizRunRepository;
import com.sahmhoot.quiz.repository.RunChoiceRepository;
import com.sahmhoot.quiz.repository.RunQuestionRepository;
import com.sahmhoot.quiz.schedule.QuizTaskScheduler;
import com.sahmhoot.quiz.service.port.QuestionSetPort;
import com.sahmhoot.quiz.service.port.QuestionSetSnapshot;
import com.sahmhoot.quiz.service.port.RoomPort;
import com.sahmhoot.quiz.service.port.RoomSnapshot;
import com.sahmhoot.quiz.service.port.RoomStatus;
import com.sahmhoot.quiz.schedule.MutableClock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 실제 DB(sahmhoot_test) 기반 퀴즈 전체 라이프사이클 및 변경 저장 통합 테스트.
 * - RoomPort(방 모듈 QuizRoomAdapter)와 QuestionSetPort(세트 모듈 QuizQuestionSetAdapter)의 실제 DB 동작 검증
 * - JPA - JDBC 간 동일 트랜잭션 공유 및 롤백 검증
 * - 퀴즈 시작 -> 문항 열림 -> 답안 제출/수정 -> 문항 마감 -> 퀴즈 종료 -> 결과 집계 -> 대기 복귀의 실제 DB 영속성 검증
 */
@SpringBootTest
@ActiveProfiles({"local", "test"})
class QuizCoreRealDbIntegrationTest {

  @TestConfiguration
  static class TestTimeConfig {
    @Bean @Primary MutableClock testClock() { return new MutableClock(Instant.now()); }
  }

  @Autowired private MutableClock testClock;

  private static final Long HOST_USER_ID = 100L;
  private static final Long STUDENT_1_USER_ID = 201L;
  private static final Long STUDENT_2_USER_ID = 202L;

  private static final Long ROOM_ID = 10L;
  private static final Long PARTICIPANT_1_ID = 501L;
  private static final Long PARTICIPANT_2_ID = 502L;

  private static final Long QUESTION_SET_ID = 30L;
  private static final Long EMPTY_QUESTION_SET_ID = 31L;

  private static final Long QUESTION_1_ID = 401L;
  private static final Long QUESTION_2_ID = 402L;

  private static final Long CHOICE_1_1_ID = 601L; // Q1 정답 (스택)
  private static final Long CHOICE_1_2_ID = 602L; // Q1 오답 (큐)
  private static final Long CHOICE_2_1_ID = 603L; // Q2 오답 (스택)
  private static final Long CHOICE_2_2_ID = 604L; // Q2 정답 (큐)

  @MockitoBean RoomPresenceService presence;
  @MockitoBean AnswerTaskScheduler answerTasks;

  @Autowired
  private JdbcTemplate jdbcTemplate;

  @Autowired
  private QuizCoreService quizCoreService;

  @Autowired
  private QuizCoreTxService quizCoreTxService;

  @Autowired
  private AnswerService answerService;

  @Autowired
  private AnswerProgressPublisher progressPublisher;

  @Autowired
  private QuizResultService quizResultService;

  @Autowired
  private RoomPort roomPort;

  @Autowired
  private QuestionSetPort questionSetPort;

  @Autowired
  private QuizRunRepository quizRunRepository;

  @Autowired
  private RunQuestionRepository runQuestionRepository;

  @Autowired
  private RunChoiceRepository runChoiceRepository;

  @MockitoSpyBean
  private AnswerRepository answerRepository;

  @MockitoBean
  private SimpMessagingTemplate messagingTemplate;

  /** 이 테스트는 마감·다음 문항을 직접 호출한다. 진짜 예약이 남아 정리된 DB에 늦게 실행되지 않도록 가짜로 둔다. */
  @MockitoBean
  private QuizTaskScheduler taskScheduler;

  @Autowired
  private ApplicationEventPublisher eventPublisher;

  @Autowired
  private PlatformTransactionManager transactionManager;

  @Autowired
  private RoomLockManager roomLockManager;

  @Autowired
  private DataSource dataSource;

  @Autowired
  private JsonMapper jsonMapper;

  private static final String QUIZ_DESTINATION = "/topic/rooms/10/quiz";

  @BeforeEach
  void setUpData() {
    testClock.setTo(Instant.now());
    cleanUpData();
    seedTestData();
  }

  @AfterEach
  void tearDown() {
    cleanUpData();
  }

  private void cleanUpData() {
    // 같은 방 ID를 재사용하므로 DB와 방별 전송 상태를 함께 정리한다.
    roomLockManager.executeWithLock(ROOM_ID, () -> progressPublisher.cancelAll(ROOM_ID));
    // 외래 키 역순으로 테스트 데이터 삭제
    jdbcTemplate.update("DELETE FROM answers WHERE participant_id IN (?, ?)", PARTICIPANT_1_ID, PARTICIPANT_2_ID);
    jdbcTemplate.update("DELETE FROM run_choices WHERE run_question_id IN (SELECT id FROM run_questions WHERE quiz_run_id IN (SELECT id FROM quiz_runs WHERE room_id = ?))", ROOM_ID);
    jdbcTemplate.update("DELETE FROM run_questions WHERE quiz_run_id IN (SELECT id FROM quiz_runs WHERE room_id = ?)", ROOM_ID);
    jdbcTemplate.update("DELETE FROM quiz_runs WHERE room_id = ?", ROOM_ID);
    jdbcTemplate.update("DELETE FROM room_participants WHERE room_id = ?", ROOM_ID);
    jdbcTemplate.update("DELETE FROM rooms WHERE id = ?", ROOM_ID);
    jdbcTemplate.update("DELETE FROM choices WHERE question_id IN (?, ?)", QUESTION_1_ID, QUESTION_2_ID);
    jdbcTemplate.update("DELETE FROM questions WHERE question_set_id IN (?, ?)", QUESTION_SET_ID, EMPTY_QUESTION_SET_ID);
    jdbcTemplate.update("DELETE FROM question_sets WHERE id IN (?, ?)", QUESTION_SET_ID, EMPTY_QUESTION_SET_ID);
    jdbcTemplate.update("DELETE FROM users WHERE id IN (?, ?, ?)", HOST_USER_ID, STUDENT_1_USER_ID, STUDENT_2_USER_ID);
  }

  private void seedTestData() {
    Timestamp now = Timestamp.from(Instant.now());

    // 1. users (host, student 1, student 2)
    jdbcTemplate.update(
        "INSERT INTO users (id, email, password_hash, name, student_number, role, email_verified, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        HOST_USER_ID, "prof@sahmhoot.com", "hash1", "김교수", null, "PROFESSOR", true, now, now
    );
    jdbcTemplate.update(
        "INSERT INTO users (id, email, password_hash, name, student_number, role, email_verified, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        STUDENT_1_USER_ID, "std1@sahmhoot.com", "hash2", "홍길동", "20260001", "STUDENT", true, now, now
    );
    jdbcTemplate.update(
        "INSERT INTO users (id, email, password_hash, name, student_number, role, email_verified, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        STUDENT_2_USER_ID, "std2@sahmhoot.com", "hash3", "이순신", "20260002", "STUDENT", true, now, now
    );

    // 2. rooms (OPEN)
    jdbcTemplate.update(
        "INSERT INTO rooms (id, host_id, title, code, status, created_at) VALUES (?, ?, ?, ?, 'OPEN', ?)",
        ROOM_ID, HOST_USER_ID, "자료구조 수업방", "987654", now
    );

    // 3. room_participants
    jdbcTemplate.update(
        "INSERT INTO room_participants (id, room_id, user_id, nickname, joined_at) VALUES (?, ?, ?, ?, ?)",
        PARTICIPANT_1_ID, ROOM_ID, STUDENT_1_USER_ID, "용감한사자", now
    );
    jdbcTemplate.update(
        "INSERT INTO room_participants (id, room_id, user_id, nickname, joined_at) VALUES (?, ?, ?, ?, ?)",
        PARTICIPANT_2_ID, ROOM_ID, STUDENT_2_USER_ID, "빠른호랑이", now
    );

    // 4. question_sets (문제 있는 세트 30, 문항 없는 세트 31)
    jdbcTemplate.update(
        "INSERT INTO question_sets (id, host_id, title, description, visibility, created_at, updated_at) VALUES (?, ?, ?, ?, 'PUBLIC', ?, ?)",
        QUESTION_SET_ID, HOST_USER_ID, "스택과 큐 퀴즈", "자료구조 1주차", now, now
    );
    jdbcTemplate.update(
        "INSERT INTO question_sets (id, host_id, title, description, visibility, created_at, updated_at) VALUES (?, ?, ?, ?, 'PUBLIC', ?, ?)",
        EMPTY_QUESTION_SET_ID, HOST_USER_ID, "빈 세트", "문항 없음", now, now
    );

    // 5. questions (2문항)
    jdbcTemplate.update(
        "INSERT INTO questions (id, question_set_id, type, content, time_limit_seconds, order_no, created_at, updated_at) VALUES (?, ?, 'MULTIPLE_CHOICE', ?, ?, ?, ?, ?)",
        QUESTION_1_ID, QUESTION_SET_ID, "LIFO 특성을 갖는 자료구조는?", 10, 1, now, now
    );
    jdbcTemplate.update(
        "INSERT INTO questions (id, question_set_id, type, content, time_limit_seconds, order_no, created_at, updated_at) VALUES (?, ?, 'MULTIPLE_CHOICE', ?, ?, ?, ?, ?)",
        QUESTION_2_ID, QUESTION_SET_ID, "FIFO 특성을 갖는 자료구조는?", 10, 2, now, now
    );

    // 6. choices (각 2개 선택지)
    jdbcTemplate.update(
        "INSERT INTO choices (id, question_id, content, order_no, is_correct) VALUES (?, ?, '스택', 1, true)",
        CHOICE_1_1_ID, QUESTION_1_ID
    );
    jdbcTemplate.update(
        "INSERT INTO choices (id, question_id, content, order_no, is_correct) VALUES (?, ?, '큐', 2, false)",
        CHOICE_1_2_ID, QUESTION_1_ID
    );
    jdbcTemplate.update(
        "INSERT INTO choices (id, question_id, content, order_no, is_correct) VALUES (?, ?, '스택', 1, false)",
        CHOICE_2_1_ID, QUESTION_2_ID
    );
    jdbcTemplate.update(
        "INSERT INTO choices (id, question_id, content, order_no, is_correct) VALUES (?, ?, '큐', 2, true)",
        CHOICE_2_2_ID, QUESTION_2_ID
    );
  }

  @Test
  @DisplayName("실제 DB: 퀴즈 시작 -> 문항 열기 -> 답안 제출/수정 -> 문항 마감 -> 퀴즈 종료 -> 결과 집계 -> 대기 복귀 전체 흐름 검증")
  void fullQuizLifecycle_persistsCorrectlyInRealDb() {
    List<QuizMessage> sentMessages = new ArrayList<>();
    List<Boolean> locksAtSend = new ArrayList<>();
    doAnswer(invocation -> {
      sentMessages.add(invocation.getArgument(1, QuizMessage.class));
      locksAtSend.add(roomLockManager.isLocked(ROOM_ID));
      return null;
    }).when(messagingTemplate).convertAndSend(eq(QUIZ_DESTINATION), any(Object.class));

    // 1. 퀴즈 시작 (startQuiz)
    StartQuizResponse startResponse = quizCoreService.startQuiz(
        ROOM_ID,
        new StartQuizRequest(QUESTION_SET_ID),
        HOST_USER_ID
    );

    Long runId = startResponse.runId();
    testClock.setTo(runQuestionRepository.findById(startResponse.firstRunQuestionId()).orElseThrow().getOpenedAt());
    assertThat(runId).isNotNull();
    assertThat(startResponse.totalQuestions()).isEqualTo(2);

    // DB 검증: rooms.status = PLAYING
    String roomStatus = jdbcTemplate.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, ROOM_ID);
    assertThat(roomStatus).isEqualTo("PLAYING");

    // DB 검증: quiz_runs 상태 및 시작일시
    String runStatus = jdbcTemplate.queryForObject("SELECT status FROM quiz_runs WHERE id = ?", String.class, runId);
    assertThat(runStatus).isEqualTo("RUNNING");

    // DB 검증: QuestionSetPort가 run_questions 및 run_choices에 스냅샷을 올바르게 복사했는지
    Integer copiedQuestionsCount = jdbcTemplate.queryForObject(
        "SELECT count(*) FROM run_questions WHERE quiz_run_id = ?", Integer.class, runId);
    assertThat(copiedQuestionsCount).isEqualTo(2);

    Integer copiedChoicesCount = jdbcTemplate.queryForObject(
        "SELECT count(*) FROM run_choices rc JOIN run_questions rq ON rc.run_question_id = rq.id WHERE rq.quiz_run_id = ?",
        Integer.class, runId);
    assertThat(copiedChoicesCount).isEqualTo(4);

    // 1번 문항은 OPEN 상태여야 함
    List<RunQuestion> questions = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(runId);
    RunQuestion q1 = questions.get(0);
    RunQuestion q2 = questions.get(1);
    assertThat(q1.getStatus()).isEqualTo(RunQuestionStatus.OPEN);
    assertThat(q1.getOpenedAt()).isNotNull();
    assertThat(q2.getStatus()).isEqualTo(RunQuestionStatus.READY);

    // 1번 문항 선택지 조회 (스택=정답, 큐=오답)
    List<RunChoice> q1Choices = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(q1.getId());
    RunChoice stackChoice = q1Choices.stream().filter(RunChoice::isCorrect).findFirst().orElseThrow();
    RunChoice queueChoice = q1Choices.stream().filter(c -> !c.isCorrect()).findFirst().orElseThrow();
    assertThat(stackChoice.getContent()).isEqualTo("스택");

    // 2. 답안 제출 (submitAnswer)
    // 참가자 1: 정답(스택) 제출 (이 테스트의 접속자는 빈 집합이므로 조기 마감 없음)
    AnswerProgressResponse progress1 = answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_1_ID,
        new SubmitAnswerRequest(q1.getId(), stackChoice.getId())
    );
    assertThat(progress1.answeredCount()).isEqualTo(1);

    // 참가자 2: 오답(큐) 제출
    AnswerProgressResponse progress2 = answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_2_ID,
        new SubmitAnswerRequest(q1.getId(), queueChoice.getId())
    );
    assertThat(progress2.answeredCount()).isEqualTo(2);

    // 참가자 2: 마감 전 답변 변경 (큐 -> 스택)
    answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_2_ID,
        new SubmitAnswerRequest(q1.getId(), stackChoice.getId())
    );

    // DB 검증: answers 테이블에 1인 1답안이 유지되고, 참가자 2의 선택지가 갱신되었는지
    Integer answerCount = jdbcTemplate.queryForObject(
        "SELECT count(*) FROM answers WHERE run_question_id = ?", Integer.class, q1.getId());
    assertThat(answerCount).isEqualTo(2);

    Long p2ChoiceId = jdbcTemplate.queryForObject(
        "SELECT run_choice_id FROM answers WHERE run_question_id = ? AND participant_id = ?",
        Long.class, q1.getId(), PARTICIPANT_2_ID);
    assertThat(p2ChoiceId).isEqualTo(stackChoice.getId());

    // 3. 1번 문항 마감 (closeQuestion)
    quizCoreService.closeQuestion(ROOM_ID, q1.getId());
    quizCoreService.closeQuestion(ROOM_ID, q1.getId());
    QuestionClosedMessage closeResult1 = (QuestionClosedMessage) sentMessages.getLast();
    assertThat(closeResult1.isLast()).isFalse();
    assertThat(closeResult1.correctChoiceId()).isEqualTo(stackChoice.getId());

    // DB 검증: 1번 문항 status = CLOSED, closed_at 기록
    String q1DbStatus = jdbcTemplate.queryForObject("SELECT status FROM run_questions WHERE id = ?", String.class, q1.getId());
    assertThat(q1DbStatus).isEqualTo("CLOSED");

    // 회차는 3초 동안 RUNNING 유지
    String runStatusAfterQ1 = jdbcTemplate.queryForObject("SELECT status FROM quiz_runs WHERE id = ?", String.class, runId);
    assertThat(runStatusAfterQ1).isEqualTo("RUNNING");

    // 4. 2번 문항 열기 (openQuestion) 및 답안 제출
    quizCoreService.openQuestion(ROOM_ID, runId, 2);
    quizCoreService.openQuestion(ROOM_ID, runId, 2);
    String q2DbStatus = jdbcTemplate.queryForObject("SELECT status FROM run_questions WHERE id = ?", String.class, q2.getId());
    assertThat(q2DbStatus).isEqualTo("OPEN");

    List<RunChoice> q2Choices = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(q2.getId());
    RunChoice q2Correct = q2Choices.stream().filter(RunChoice::isCorrect).findFirst().orElseThrow();
    RunChoice q2Incorrect = q2Choices.stream().filter(c -> !c.isCorrect()).findFirst().orElseThrow();

    // 참가자 1: 정답, 참가자 2: 오답 제출
    answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID, new SubmitAnswerRequest(q2.getId(), q2Correct.getId()));
    answerService.submitAnswer(ROOM_ID, PARTICIPANT_2_ID, new SubmitAnswerRequest(q2.getId(), q2Incorrect.getId()));

    // 2번 문항 마감 (마지막 문항)
    quizCoreService.closeQuestion(ROOM_ID, q2.getId());
    QuestionClosedMessage closeResult2 = (QuestionClosedMessage) sentMessages.getLast();
    assertThat(closeResult2.isLast()).isTrue();

    // 5. 퀴즈 종료 및 결과 집계 (finishQuiz)
    QuizResultResponse finalResult = quizCoreService.finishQuiz(ROOM_ID, runId);
    assertThat(finalResult).isNotNull();
    assertThat(finalResult.questions()).hasSize(2);
    assertThat(quizCoreService.finishQuiz(ROOM_ID, runId)).isNull();

    // DB 검증: 회차 FINISHED, 방 상태는 결과 화면 동안 PLAYING 유지
    String finishedRunStatus = jdbcTemplate.queryForObject("SELECT status FROM quiz_runs WHERE id = ?", String.class, runId);
    assertThat(finishedRunStatus).isEqualTo("FINISHED");
    String roomStatusOnResult = jdbcTemplate.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, ROOM_ID);
    assertThat(roomStatusOnResult).isEqualTo("PLAYING");

    // 집계 내용 검증
    QuizResultResponse.QuestionResultDetail resQ1 = finalResult.questions().get(0);
    assertThat(resQ1.answeredCount()).isEqualTo(2);
    assertThat(resQ1.correctCount()).isEqualTo(2);
    assertThat(resQ1.incorrectCount()).isEqualTo(0);

    QuizResultResponse.QuestionResultDetail resQ2 = finalResult.questions().get(1);
    assertThat(resQ2.answeredCount()).isEqualTo(2);
    assertThat(resQ2.correctCount()).isEqualTo(1);
    assertThat(resQ2.incorrectCount()).isEqualTo(1);

    // 6. 결과 닫기 / 대기로 복귀 (closeResult)
    quizCoreService.closeResult(ROOM_ID, HOST_USER_ID);
    String roomStatusAfterClose = jdbcTemplate.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, ROOM_ID);
    assertThat(roomStatusAfterClose).isEqualTo("OPEN");

    assertThatThrownBy(() -> quizCoreService.closeResult(ROOM_ID, HOST_USER_ID))
        .isInstanceOf(BusinessException.class);
    verify(messagingTemplate, times(6)).convertAndSend(eq(QUIZ_DESTINATION), any(QuizMessage.class));
    assertThat(locksAtSend).containsExactly(true, true, true, true, true, true);
    assertThat(sentMessages).extracting(QuizMessage::type).containsExactly(
        "QUESTION_OPENED", "QUESTION_CLOSED", "QUESTION_OPENED", "QUESTION_CLOSED", "QUIZ_FINISHED", "ROOM_WAITING");
    for (QuizMessage message : sentMessages) {
      assertThat(message.sentAt()).isNotNull();
      if (message instanceof QuestionOpenedMessage opened) {
        var json = jsonMapper.valueToTree(opened);
        assertThat(json.has("correctChoiceId")).isFalse();
        for (var choiceJson : json.get("choices")) {
          assertThat(choiceJson.has("correct")).isFalse();
          assertThat(choiceJson.has("isCorrect")).isFalse();
          assertThat(choiceJson.has("correctChoiceId")).isFalse();
        }
        assertThat(opened.choices()).hasSize(2);
      }
    }
  }

  @Test
  @DisplayName("실제 DB: EMPTY_QUESTION_SET 발생 시 퀴즈 회차 생성 및 rooms.status=PLAYING 변경이 정상 롤백된다")
  void startQuiz_emptyQuestionSet_rollsBackRoomStatusAndRun() {
    // 빈 문제집(31)으로 퀴즈 시작 시도 -> EMPTY_QUESTION_SET 예외 발생
    assertThatThrownBy(() -> quizCoreTxService.startQuiz(
        ROOM_ID,
        new StartQuizRequest(EMPTY_QUESTION_SET_ID),
        HOST_USER_ID
    )).isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.EMPTY_QUESTION_SET);

    // DB 검증: 트랜잭션 롤백으로 rooms.status가 PLAYING으로 남지 않고 OPEN으로 유지되어야 함
    String roomStatus = jdbcTemplate.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, ROOM_ID);
    assertThat(roomStatus).isEqualTo("OPEN");

    // DB 검증: quiz_runs 레코드도 롤백되어 저장되지 않아야 함
    Integer runCount = jdbcTemplate.queryForObject("SELECT count(*) FROM quiz_runs WHERE room_id = ?", Integer.class, ROOM_ID);
    assertThat(runCount).isEqualTo(0);
    verifyNoInteractions(messagingTemplate);
  }

  @Test
  @DisplayName("상태 변경이 다른 DB 연결에서도 커밋된 뒤, 같은 스레드의 방 잠금 안에서 발행한다")
  void publishesAfterDatabaseCommitBeforeReleasingRoomLock() {
    Thread caller = Thread.currentThread();
    List<Thread> sendingThreads = new ArrayList<>();
    List<Boolean> locksAtSend = new ArrayList<>();
    List<String> committedStatuses = new ArrayList<>();
    doAnswer(invocation -> {
      sendingThreads.add(Thread.currentThread());
      locksAtSend.add(roomLockManager.isLocked(ROOM_ID));
      // 새 연결로 읽어 커밋 전의 같은 트랜잭션 값을 보는 테스트가 되지 않게 한다.
      try (var connection = dataSource.getConnection();
          var statement = connection.prepareStatement("SELECT status FROM rooms WHERE id = ?")) {
        statement.setLong(1, ROOM_ID);
        try (var result = statement.executeQuery()) {
          if (result.next()) {
            committedStatuses.add(result.getString(1));
          }
        }
      }
      return null;
    }).when(messagingTemplate).convertAndSend(eq(QUIZ_DESTINATION), any(Object.class));

    quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);

    verify(messagingTemplate).convertAndSend(eq(QUIZ_DESTINATION), any(QuestionOpenedMessage.class));
    // AFTER_COMMIT 콜백 안의 예외는 프레임워크에 로깅될 수 있으므로 관찰한 값을 밖에서 검증한다.
    assertThat(sendingThreads).containsExactly(caller);
    assertThat(locksAtSend).containsExactly(true);
    assertThat(committedStatuses).containsExactly("PLAYING");
    assertThat(roomLockManager.isLocked(ROOM_ID)).isFalse();
  }

  @Test
  @DisplayName("이벤트를 준비한 후 트랜잭션이 롤백되면 메시지를 전송하지 않는다")
  void rollbackAfterEventRegistrationDoesNotSend() {
    roomLockManager.executeWithLock(ROOM_ID, () ->
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
          quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);
          verifyNoInteractions(messagingTemplate);
          status.setRollbackOnly();
        }));

    verifyNoInteractions(messagingTemplate);
    assertThat(jdbcTemplate.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, ROOM_ID))
        .isEqualTo("OPEN");
    assertThat(quizRunRepository.findTopByRoomIdOrderByIdDesc(ROOM_ID)).isEmpty();
  }

  @Test
  @DisplayName("외부 트랜잭션에 참여해 커밋·발행이 방 잠금 해제 후로 밀리는 호출을 거부한다")
  void outerTransactionCannotDeferPublishingBeyondRoomLock() {
    new TransactionTemplate(transactionManager).executeWithoutResult(status ->
        assertThatThrownBy(() -> quizCoreService.startQuiz(
            ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("before starting a transaction"));

    verifyNoInteractions(messagingTemplate);
    assertThat(quizRunRepository.findTopByRoomIdOrderByIdDesc(ROOM_ID)).isEmpty();
    assertThat(roomLockManager.isLocked(ROOM_ID)).isFalse();
  }

  @Test
  @DisplayName("트랜잭션 밖에서 준비한 이벤트는 발행하지 않는다")
  void eventOutsideTransactionDoesNotSend() {
    eventPublisher.publishEvent(new QuizStateChangedEvent(ROOM_ID, RoomWaitingMessage.of(Instant.now())));

    verifyNoInteractions(messagingTemplate);
  }

  @Test
  @DisplayName("퀴즈 중단은 한 번만 발행하고 중복 중단·종료 호출은 추가 메시지를 만들지 않는다")
  void abortPublishesOnce() {
    StartQuizResponse start = quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);
    clearInvocations(messagingTemplate);

    quizCoreService.abortQuiz(ROOM_ID, start.runId(), HOST_USER_ID);
    assertThatThrownBy(() -> quizCoreService.abortQuiz(ROOM_ID, start.runId(), HOST_USER_ID))
        .isInstanceOf(BusinessException.class);
    assertThat(quizCoreService.finishQuiz(ROOM_ID, start.runId())).isNull();

    ArgumentCaptor<QuizMessage> message = ArgumentCaptor.forClass(QuizMessage.class);
    verify(messagingTemplate).convertAndSend(eq(QUIZ_DESTINATION), message.capture());
    assertThat(message.getValue()).isInstanceOfSatisfying(QuizCanceledMessage.class,
        canceled -> assertThat(canceled.runId()).isEqualTo(start.runId()));
  }

  @Test
  @DisplayName("실제 DB: RoomPort(방 모듈 구현) 및 QuestionSetPort(세트 모듈 구현) 기본 조회 검증")
  void ports_directDbVerification() {
    // 1. RoomPort: 방 모듈의 QuizRoomAdapter가 실행된다.
    RoomSnapshot room = roomPort.findRoom(ROOM_ID).orElseThrow();
    assertThat(room.id()).isEqualTo(ROOM_ID);
    assertThat(room.hostId()).isEqualTo(HOST_USER_ID);
    assertThat(room.status()).isEqualTo(RoomStatus.OPEN);

    // 참가자 ID 조회
    assertThat(roomPort.findParticipantId(ROOM_ID, STUDENT_1_USER_ID)).contains(PARTICIPANT_1_ID);

    // 없는 참가자·없는 방은 오류 대신 빈 값 (오류는 퀴즈 서비스가 판단한다)
    assertThat(roomPort.findParticipantId(ROOM_ID, 9999L)).isEmpty();
    assertThat(roomPort.findRoom(9999L)).isEmpty();

    // 2. QuestionSetPort: 세트 모듈의 QuizQuestionSetAdapter가 실행된다.
    QuestionSetSnapshot qs = questionSetPort.findQuestionSet(QUESTION_SET_ID).orElseThrow();
    assertThat(qs.id()).isEqualTo(QUESTION_SET_ID);
    assertThat(qs.hostId()).isEqualTo(HOST_USER_ID);
    assertThat(qs.title()).isEqualTo("스택과 큐 퀴즈");

    // 없는 세트는 오류 대신 빈 값 (오류는 퀴즈 서비스가 판단한다)
    assertThat(questionSetPort.findQuestionSet(9999L)).isEmpty();
  }

  @Test
  @DisplayName("RoomPort 상태 변경은 호출자 트랜잭션 없이는 실행하지 않고 롤백에 함께 참여한다")
  void roomPortStatusUpdateRequiresCallerTransaction() {
    assertThatThrownBy(() -> roomPort.updateStatus(ROOM_ID, RoomStatus.PLAYING))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(roomPort.findRoom(ROOM_ID).orElseThrow().status()).isEqualTo(RoomStatus.OPEN);

    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
      roomPort.updateStatus(ROOM_ID, RoomStatus.PLAYING);
      assertThat(roomPort.findRoom(ROOM_ID).orElseThrow().status()).isEqualTo(RoomStatus.PLAYING);
      status.setRollbackOnly();
    });
    assertThat(roomPort.findRoom(ROOM_ID).orElseThrow().status()).isEqualTo(RoomStatus.OPEN);
  }

  @Test
  @DisplayName("RoomPort 상태 변경은 방 엔티티의 전환 규칙을 따른다 (대기 방 대기 복귀·종료 전환·없는 방 거부)")
  void roomPortStatusUpdateFollowsRoomTransitionRules() {
    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
      assertThatThrownBy(() -> roomPort.updateStatus(ROOM_ID, RoomStatus.OPEN))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> roomPort.updateStatus(ROOM_ID, RoomStatus.CLOSED))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> roomPort.updateStatus(9999L, RoomStatus.PLAYING))
          .isInstanceOf(IllegalStateException.class);
      status.setRollbackOnly();
    });
    assertThat(roomPort.findRoom(ROOM_ID).orElseThrow().status()).isEqualTo(RoomStatus.OPEN);
  }

  @Test
  @DisplayName("QuestionSetPort 복사는 호출자 트랜잭션 없이는 실행하지 않고 롤백에 함께 참여한다")
  void questionSetCopyRequiresCallerTransaction() {
    QuizRun run = quizRunRepository.saveAndFlush(QuizRun.builder()
        .roomId(ROOM_ID).questionSetId(QUESTION_SET_ID).status(QuizRunStatus.RUNNING)
        .startedAt(Instant.now()).build());

    assertThatThrownBy(() -> questionSetPort.copyQuestionsToQuizRun(QUESTION_SET_ID, run.getId()))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(run.getId())).isEmpty();

    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
      assertThat(questionSetPort.copyQuestionsToQuizRun(QUESTION_SET_ID, run.getId())).isEqualTo(2);
      assertThat(runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(run.getId())).hasSize(2);
      status.setRollbackOnly();
    });
    assertThat(runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(run.getId())).isEmpty();
    assertThat(jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM run_choices rc JOIN run_questions rq ON rc.run_question_id = rq.id WHERE rq.quiz_run_id = ?",
        Integer.class, run.getId())).isZero();
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 700})
  void fractionalClockKeepsAnswerAcceptanceAlignedWithQuestionOpening(int fractionMillis) {
    testClock.setTo(Instant.parse("2026-11-27T10:00:00Z").plusMillis(fractionMillis));
    var started = quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);
    var opened = ArgumentCaptor.forClass(QuestionOpenedMessage.class);
    verify(messagingTemplate).convertAndSend(eq(QUIZ_DESTINATION), opened.capture());
    var first = opened.getValue();
    Instant firstStart = first.closesAt().minusSeconds(first.timeLimitSeconds());
    assertThat(firstStart).isEqualTo(Instant.parse("2026-11-27T10:00:04Z"));
    assertThat(runQuestionRepository.findById(first.runQuestionId()).orElseThrow().getOpenedAt())
        .isEqualTo(firstStart);
    var firstChoice = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(first.runQuestionId()).getFirst();
    var firstAnswer = new SubmitAnswerRequest(first.runQuestionId(), firstChoice.getId());
    testClock.setTo(firstStart.minusMillis(1));
    assertThatThrownBy(() -> answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID, firstAnswer))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CLOSED));
    testClock.setTo(firstStart);
    assertThat(answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID, firstAnswer).answeredCount()).isEqualTo(1);

    quizCoreService.closeQuestion(ROOM_ID, first.runQuestionId());
    testClock.setTo(firstStart.plusSeconds(8).plusMillis(700));
    quizCoreService.openQuestion(ROOM_ID, started.runId(), 2);
    var next = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(started.runId()).get(1);
    var nextChoice = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(next.getId()).getFirst();
    testClock.setTo(Instant.now(testClock).plusMillis(100));
    assertThat(answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID,
        new SubmitAnswerRequest(next.getId(), nextChoice.getId())).answeredCount()).isEqualTo(1);
  }

  @Test
  void answerProgressIsSentAfterCommitWhileRoomLockIsHeld() {
    var started = quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);
    testClock.setTo(runQuestionRepository.findById(started.firstRunQuestionId()).orElseThrow().getOpenedAt());
    var choice = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(started.firstRunQuestionId()).getFirst();
    var committedCounts = new ArrayList<Integer>();
    var lockStates = new ArrayList<Boolean>();
    var transactionStates = new ArrayList<Boolean>();
    doAnswer(call -> {
      // 별도 연결로 조회해 커밋 완료를 확인한다. 검증은 콜백 밖에서 수행한다.
      try (var connection = dataSource.getConnection();
          var query = connection.prepareStatement("SELECT COUNT(*) FROM answers WHERE run_question_id = ?")) {
        query.setLong(1, started.firstRunQuestionId());
        try (var result = query.executeQuery()) {
          result.next();
          committedCounts.add(result.getInt(1));
        }
      }
      lockStates.add(roomLockManager.isLocked(ROOM_ID));
      transactionStates.add(TransactionSynchronizationManager.isActualTransactionActive());
      return null;
    }).when(messagingTemplate).convertAndSendToUser(eq(HOST_USER_ID.toString()), eq("/queue/rooms/10/stats"), any(AnswerProgressMessage.class));

    answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID,
        new SubmitAnswerRequest(started.firstRunQuestionId(), choice.getId()));

    assertThat(committedCounts).containsExactly(1);
    assertThat(lockStates).containsExactly(true);
    assertThat(transactionStates).containsExactly(false);
  }

  @Test
  void rolledBackAnswerDoesNotPublishProgressOrCloseQuestion() {
    var started = quizCoreService.startQuiz(ROOM_ID, new StartQuizRequest(QUESTION_SET_ID), HOST_USER_ID);
    testClock.setTo(runQuestionRepository.findById(started.firstRunQuestionId()).orElseThrow().getOpenedAt());
    var choice = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(started.firstRunQuestionId()).getFirst();
    clearInvocations(messagingTemplate);
    org.mockito.Mockito.doThrow(new IllegalStateException("test count failure"))
        .when(answerRepository).countByRunQuestionId(started.firstRunQuestionId());

    assertThatThrownBy(() -> answerService.submitAnswer(ROOM_ID, PARTICIPANT_1_ID,
        new SubmitAnswerRequest(started.firstRunQuestionId(), choice.getId()))).isInstanceOf(IllegalStateException.class);

    assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM answers WHERE run_question_id = ?",
        Integer.class, started.firstRunQuestionId())).isZero();
    assertThat(runQuestionRepository.findById(started.firstRunQuestionId()).orElseThrow().isOpen()).isTrue();
    verifyNoInteractions(messagingTemplate);
  }

  @Test
  @DisplayName("실제 DB: 접속 중인 참여자 전원 응답 시 문항이 즉시 마감되고 DB에 반영된다")
  void submitAnswer_whenAllOnlineParticipantsAnswered_immediatelyClosesQuestionInRealDb() {
    org.mockito.Mockito.when(presence.getOnlineParticipantIds(ROOM_ID))
        .thenReturn(java.util.Set.of(PARTICIPANT_1_ID, PARTICIPANT_2_ID));
    // 1. 퀴즈 시작
    StartQuizResponse startResponse = quizCoreTxService.startQuiz(
        ROOM_ID,
        new StartQuizRequest(QUESTION_SET_ID),
        HOST_USER_ID
    );
    Long q1Id = startResponse.firstRunQuestionId();
    testClock.setTo(runQuestionRepository.findById(q1Id).orElseThrow().getOpenedAt());

    List<RunChoice> q1Choices = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(q1Id);
    RunChoice stackChoice = q1Choices.stream().filter(RunChoice::isCorrect).findFirst().orElseThrow();
    RunChoice queueChoice = q1Choices.stream().filter(c -> !c.isCorrect()).findFirst().orElseThrow();

    // 2. 참가자 1 응답 (접속 중인 참가자 2명) -> 문항 여전히 OPEN
    AnswerProgressResponse progress1 = answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_1_ID,
        new SubmitAnswerRequest(q1Id, stackChoice.getId())
    );
    assertThat(progress1.answeredCount()).isEqualTo(1);
    String statusAfterP1 = jdbcTemplate.queryForObject(
        "SELECT status FROM run_questions WHERE id = ?", String.class, q1Id);
    assertThat(statusAfterP1).isEqualTo("OPEN");

    // 3. 참가자 2 응답 -> 접속 중인 참가자 전원 응답으로 즉시 마감 트리거
    AnswerProgressResponse progress2 = answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_2_ID,
        new SubmitAnswerRequest(q1Id, queueChoice.getId())
    );
    assertThat(progress2.answeredCount()).isEqualTo(2);

    // DB 검증: run_questions status가 CLOSED로 변경되고 closed_at이 기록됨
    String statusAfterP2 = jdbcTemplate.queryForObject(
        "SELECT status FROM run_questions WHERE id = ?", String.class, q1Id);
    assertThat(statusAfterP2).isEqualTo("CLOSED");
    Timestamp closedAt = jdbcTemplate.queryForObject(
        "SELECT closed_at FROM run_questions WHERE id = ?", Timestamp.class, q1Id);
    assertThat(closedAt).isNotNull();

    // 4. 마감 후 추가 제출 시도 시 QUESTION_CLOSED 예외 발생
    assertThatThrownBy(() -> answerService.submitAnswer(
        ROOM_ID,
        PARTICIPANT_2_ID,
        new SubmitAnswerRequest(q1Id, stackChoice.getId())
    )).isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.QUESTION_CLOSED);

    // 5. 이미 즉시 마감된 문항에 대해 중복 closeQuestion 호출 시 무시(ignored) 처리
    CloseQuestionResult duplicateClose = quizCoreTxService.closeQuestion(ROOM_ID, q1Id);
    assertThat(duplicateClose.processed()).isFalse();
  }
}
