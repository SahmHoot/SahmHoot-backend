package com.sahmhoot.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

import com.sahmhoot.questionset.auth.QuestionSetCurrentUser;
import com.sahmhoot.questionset.dto.ChoiceRequest;
import com.sahmhoot.questionset.dto.CreateQuestionSetRequest;
import com.sahmhoot.questionset.dto.QuestionWriteRequest;
import com.sahmhoot.questionset.entity.QuestionType;
import com.sahmhoot.questionset.entity.Visibility;
import com.sahmhoot.questionset.service.QuestionService;
import com.sahmhoot.questionset.service.QuestionSetService;
import com.sahmhoot.quiz.dto.StartQuizRequest;
import com.sahmhoot.quiz.dto.StartQuizResponse;
import com.sahmhoot.quiz.dto.SubmitAnswerRequest;
import com.sahmhoot.quiz.schedule.AnswerTaskScheduler;
import com.sahmhoot.room.service.RoomPresenceService;
import com.sahmhoot.quiz.dto.message.QuestionClosedMessage;
import com.sahmhoot.quiz.dto.message.QuestionOpenedMessage;
import com.sahmhoot.quiz.dto.message.QuizFinishedMessage;
import com.sahmhoot.quiz.entity.RunQuestion;
import com.sahmhoot.quiz.entity.RunQuestionStatus;
import com.sahmhoot.quiz.exception.BusinessException;
import com.sahmhoot.quiz.exception.ErrorCode;
import com.sahmhoot.quiz.lock.RoomLockManager;
import com.sahmhoot.quiz.repository.RunChoiceRepository;
import com.sahmhoot.quiz.repository.RunQuestionRepository;
import com.sahmhoot.quiz.schedule.ManualQuizTaskScheduler;
import com.sahmhoot.quiz.schedule.MutableClock;
import com.sahmhoot.room.dto.CreateRoomRequest;
import com.sahmhoot.room.service.RoomManagementService;
import com.sahmhoot.room.service.RoomService;
import com.sahmhoot.user.Role;
import com.sahmhoot.user.User;
import com.sahmhoot.user.UserRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * #23 완료 기준 통합 테스트 (실제 DB).
 *
 * <p>진짜 서비스·트랜잭션·방 잠금·DB를 그대로 쓰고, 시간만 가짜로 바꾼다.
 * <ul>
 *   <li>{@link MutableClock}: 퀴즈 서비스가 읽는 "지금"을 테스트가 손으로 넘긴다.</li>
 *   <li>{@link ManualQuizTaskScheduler}: 예약을 적어만 두고, {@code runNext()}를 부를 때 가장 이른 예약을
 *       그 시각으로 시계를 옮겨 실행한다. 그래서 20초짜리 문항도 기다리지 않는다.</li>
 * </ul>
 * 두 가짜는 {@code @Primary}로 등록되어, 이 테스트 안에서만 진짜 시계·예약 도구 대신 쓰인다.
 * DB가 시각을 초 단위로 저장하므로 시계는 정수 초로 둔다. 초 미만 시각을 확인하는 테스트만 예외다.
 */
@SpringBootTest
@ActiveProfiles("test")
class QuizAutoProgressIntegrationTest {

  /** 첫 문항 풀이 시작 시각. 시작 요청은 준비 시간 3초 전이다. */
  private static final Instant T0 = Instant.parse("2026-11-04T10:00:00Z");

  @TestConfiguration
  static class FakeTimeConfig {

    @Bean
    @Primary
    MutableClock testClock() {
      return new MutableClock(T0.minusSeconds(3));
    }

    @Bean
    @Primary
    ManualQuizTaskScheduler manualQuizTaskScheduler(MutableClock testClock) {
      return new ManualQuizTaskScheduler(testClock);
    }
  }

  @MockitoBean RoomPresenceService presence;
  @MockitoBean AnswerTaskScheduler answerTasks;

  @Autowired MutableClock clock;
  @Autowired ManualQuizTaskScheduler scheduler;
  @Autowired UserRepository users;
  @Autowired RoomService roomService;
  @Autowired RoomManagementService roomManagement;
  @Autowired QuestionSetService setService;
  @Autowired QuestionService questionService;
  @Autowired QuizCoreService quizCoreService;
  @Autowired QuizRecoveryService recovery;
  @Autowired QuizRecoveryReader recoveryReader;
  @Autowired RoomLockManager locks;
  @Autowired AnswerService answerService;
  @Autowired RunQuestionRepository runQuestions;
  @Autowired RunChoiceRepository runChoices;
  @Autowired JdbcTemplate jdbc;
  /** 학생 화면에 보내는 메시지를 가로채 순서를 확인한다. */
  @MockitoBean SimpMessagingTemplate messaging;

  private User professor;
  private User student;
  private Long roomId;

  @BeforeEach void setup() {
    clock.setTo(T0.minusSeconds(3));
    scheduler.reset();
    professor = user(Role.PROFESSOR, "김교수");
    student = user(Role.STUDENT, "이학생");
    roomId = roomService.create(professor.getId(), new CreateRoomRequest("자료구조")).id();
  }

  /** 이 테스트가 만든 교수·학생의 데이터만 자식 테이블부터 지운다. */
  @AfterEach void cleanup() {
    Long id = professor.getId();
    jdbc.update("DELETE FROM answers WHERE run_question_id IN (SELECT rq.id FROM run_questions rq "
        + "JOIN quiz_runs r ON rq.quiz_run_id = r.id JOIN rooms m ON r.room_id = m.id WHERE m.host_id = ?)", id);
    jdbc.update("DELETE FROM run_choices WHERE run_question_id IN (SELECT rq.id FROM run_questions rq "
        + "JOIN quiz_runs r ON rq.quiz_run_id = r.id JOIN rooms m ON r.room_id = m.id WHERE m.host_id = ?)", id);
    jdbc.update("DELETE FROM run_questions WHERE quiz_run_id IN (SELECT r.id FROM quiz_runs r "
        + "JOIN rooms m ON r.room_id = m.id WHERE m.host_id = ?)", id);
    jdbc.update("DELETE FROM quiz_runs WHERE room_id IN (SELECT id FROM rooms WHERE host_id = ?)", id);
    jdbc.update("DELETE FROM room_participants WHERE room_id IN (SELECT id FROM rooms WHERE host_id = ?)", id);
    jdbc.update("DELETE FROM rooms WHERE host_id = ?", id);
    jdbc.update("DELETE FROM choices WHERE question_id IN (SELECT q.id FROM questions q "
        + "JOIN question_sets s ON q.question_set_id = s.id WHERE s.host_id = ?)", id);
    jdbc.update("DELETE FROM questions WHERE question_set_id IN (SELECT id FROM question_sets WHERE host_id = ?)", id);
    jdbc.update("DELETE FROM question_sets WHERE host_id = ?", id);
    users.deleteById(id);
    users.deleteById(student.getId());
  }

  @Test
  @DisplayName("3문항 세트가 사람 조작 없이 결과(FINISHED)까지 진행되고, 각 문항은 제한시간 + 1초에 한 번 닫힌다")
  void threeQuestionsProgressToResultWithoutHumanAction() {
    StartQuizResponse started = startQuiz(10, 20, 30);

    // 예약만 차례대로 실행한다. 사람이 부르는 것은 시작뿐이다.
    scheduler.runAll();

    List<RunQuestion> questions = runQuestions.findByQuizRunIdOrderByOrderNoAsc(started.runId());
    assertThat(questions).allMatch(RunQuestion::isClosed);
    // 1번 0초 열림 → 11초 닫힘 → 19초 2번 열림 → 40초 닫힘 → 48초 3번 열림 → 79초 닫힘 → 87초 결과
    assertThat(questions).extracting(RunQuestion::getClosesAt)
        .containsExactly(T0.plusSeconds(10), T0.plusSeconds(39), T0.plusSeconds(78));
    assertThat(questions).extracting(RunQuestion::getClosedAt)
        .containsExactly(T0.plusSeconds(11), T0.plusSeconds(40), T0.plusSeconds(79));
    assertThat(runStatus(started.runId())).isEqualTo("FINISHED");
    assertThat(clock.instant()).isEqualTo(T0.plusSeconds(87));

    // 마감 3번 + 다음 문항 열기 2번 + 결과 1번. 마감이 두 번 실행되거나 빠진 예약이 없다.
    assertThat(scheduler.executedCount()).isEqualTo(6);
    assertThat(sentMessageTypes()).containsExactly(
        QuestionOpenedMessage.class, QuestionClosedMessage.class,
        QuestionOpenedMessage.class, QuestionClosedMessage.class,
        QuestionOpenedMessage.class, QuestionClosedMessage.class,
        QuizFinishedMessage.class);
  }

  @Test
  @DisplayName("전원 응답으로 먼저 닫힌 문항의 원래 마감 예약은 늦게 실행돼도 아무것도 하지 않는다")
  void lateCloseForAlreadyClosedQuestionDoesNothing() {
    StartQuizResponse started = startQuiz(10, 20);
    Long first = started.firstRunQuestionId();

    // 5초에 조기 마감(전원 응답 시 AnswerService가 부르는 것과 같은 메서드)
    clock.setTo(T0.plusSeconds(5));
    quizCoreService.closeQuestion(roomId, first);
    // 남은 예약: 11초 원래 마감과 13초 2번 열기
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(11), T0.plusSeconds(13));

    scheduler.runNext();   // 11초: 1번의 늦은 마감 예약은 무시
    scheduler.runNext();   // 13초: 2번 열기(34초 마감 예약)

    List<RunQuestion> questions = runQuestions.findByQuizRunIdOrderByOrderNoAsc(started.runId());
    assertThat(questions.get(0).getClosedAt()).isEqualTo(T0.plusSeconds(5));
    assertThat(questions.get(1).getStatus()).isEqualTo(RunQuestionStatus.OPEN);
    // 늦은 예약이 다음 진행을 또 걸지 않았다: 남은 것은 2번의 마감 하나뿐
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(34));
  }

  @Test
  @DisplayName("closes_at + 1초가 지난 답은 마감 예약이 아직 실행되지 않았어도 QUESTION_CLOSED로 거부된다")
  void answerAfterDeadlineIsRejected() {
    StartQuizResponse started = startQuiz(10);
    Long participantId = joinAsStudent();
    Long choiceId = runChoices.findByRunQuestionIdOrderByOrderNoAsc(started.firstRunQuestionId()).getFirst().getId();

    // 마감 10초 + 허용 1초를 넘긴 12초. 마감 예약(11초)은 일부러 실행하지 않는다.
    clock.setTo(T0.plusSeconds(12));

    assertThatThrownBy(() -> answerService.submitAnswer(roomId, participantId,
        new SubmitAnswerRequest(started.firstRunQuestionId(), choiceId)))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.QUESTION_CLOSED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answers WHERE run_question_id = ?",
        Integer.class, started.firstRunQuestionId())).isZero();
  }

  @Test
  @DisplayName("퀴즈를 중단하면 그 방의 예약이 모두 취소되어 이후 실행되는 예약이 0건이다")
  void abortCancelsAllRoomTasks() {
    StartQuizResponse started = startQuiz(10, 20);
    assertThat(scheduler.pendingCount(roomId)).isEqualTo(1);

    clock.setTo(T0.plusSeconds(3));
    quizCoreService.abortQuiz(roomId, started.runId(), professor.getId());

    assertThat(scheduler.pendingCount(roomId)).isZero();
    assertThat(scheduler.executedCount()).isZero();
    assertThat(runStatus(started.runId())).isEqualTo("ABORTED");
  }

  @Test
  @DisplayName("수업을 종료하면 방 모듈의 취소 연결을 통해 그 방의 예약이 모두 취소된다")
  void roomCloseCancelsAllRoomTasks() {
    StartQuizResponse started = startQuiz(10, 20);
    assertThat(scheduler.pendingCount(roomId)).isEqualTo(1);

    roomManagement.close(roomId, professor.getId());

    assertThat(scheduler.pendingCount(roomId)).isZero();
    assertThat(scheduler.executedCount()).isZero();
    assertThat(runStatus(started.runId())).isEqualTo("ABORTED");
    assertThat(jdbc.queryForObject("SELECT status FROM rooms WHERE id = ?", String.class, roomId))
        .isEqualTo("CLOSED");
  }

  @Test
  @DisplayName("초 미만 시각에 시작해도 저장·예약·답 검증이 같은 마감 시각을 쓰고 정답 연출 3초와 확인 카운트다운 5초는 총 8초다")
  void fractionalStartKeepsDeadlineAndFeedbackConsistent() {
    // 10:00:00.200 + 10초 = 10:00:10.200 → 올림해서 11초가 마감, 12초가 허용 끝이다.
    clock.setTo(T0.minusSeconds(3).plusMillis(200));
    StartQuizResponse started = startQuiz(10, 20);
    Long participantId = joinAsStudent();
    Long choiceId = runChoices.findByRunQuestionIdOrderByOrderNoAsc(started.firstRunQuestionId()).getFirst().getId();

    assertThat(started.closesAt()).isEqualTo(T0.plusSeconds(11));
    assertThat(runQuestions.findById(started.firstRunQuestionId()).orElseThrow().getClosesAt())
        .isEqualTo(T0.plusSeconds(11));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(12));

    // 허용 끝 직전의 답은 받는다. 온라인 참여자를 한 명 더 두어 전원 응답 조기 마감은 일어나지 않게 한다.
    org.mockito.Mockito.when(presence.getOnlineParticipantIds(roomId)).thenReturn(Set.of(participantId, -1L));
    clock.setTo(T0.plusMillis(11_900));
    answerService.submitAnswer(roomId, participantId,
        new SubmitAnswerRequest(started.firstRunQuestionId(), choiceId));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answers WHERE run_question_id = ?",
        Integer.class, started.firstRunQuestionId())).isOne();

    scheduler.runNext();

    assertThat(clock.instant()).isEqualTo(T0.plusSeconds(12));
    assertThat(runQuestions.findById(started.firstRunQuestionId()).orElseThrow().getClosedAt())
        .isEqualTo(T0.plusSeconds(12));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(20));
  }

  @Test
  @DisplayName("마감 예약이 늦게 실행돼도 다음 문항은 실제 처리 8초 뒤에 열리고, 닫힌 시각은 closesAt + 1초로 기록된다")
  void delayedCloseKeepsEightSecondFeedback() {
    StartQuizResponse started = startQuiz(10, 20);

    // 11초에 걸린 마감 예약이 16초에야 실행된 상황
    clock.setTo(T0.plusSeconds(16));
    scheduler.runNext();

    assertThat(runQuestions.findById(started.firstRunQuestionId()).orElseThrow().getClosedAt())
        .isEqualTo(T0.plusSeconds(11));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(24));

    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(messaging, atLeastOnce()).convertAndSend(eq("/topic/rooms/" + roomId + "/quiz"), sent.capture());
    assertThat(sent.getAllValues()).filteredOn(QuestionClosedMessage.class::isInstance).singleElement()
        .isInstanceOfSatisfying(QuestionClosedMessage.class,
            message -> assertThat(message.nextOpensAt()).isEqualTo(T0.plusSeconds(24)));

    scheduler.runNext();

    assertThat(runQuestions.findByQuizRunIdOrderByOrderNoAsc(started.runId()).get(1).getOpenedAt())
        .isEqualTo(T0.plusSeconds(24));
  }

  @Test
  @DisplayName("메모리 예약을 잃어도 DB의 기존 마감 시각을 복구하고 전체 퀴즈를 중복 없이 끝낸다 (#25)")
  void recoversOpenQuestionWithoutResettingItsTime() {
    StartQuizResponse started = startQuiz(10, 20);
    scheduler.reset();
    clock.setTo(T0.plusSeconds(5));

    recovery.recoverRunningQuizzes();

    RunQuestion first = runQuestions.findById(started.firstRunQuestionId()).orElseThrow();
    assertThat(first.getOpenedAt()).isEqualTo(T0);
    assertThat(first.getClosesAt()).isEqualTo(T0.plusSeconds(10));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(11));
    scheduler.runAll();
    assertThat(runStatus(started.runId())).isEqualTo("FINISHED");
    assertThat(sentMessageTypes()).containsExactly(QuestionOpenedMessage.class, QuestionClosedMessage.class,
        QuestionOpenedMessage.class, QuestionClosedMessage.class, QuizFinishedMessage.class);
  }

  @Test
  @DisplayName("재시작 시 이미 지난 열린 문항을 즉시 닫고 처리 시각부터 피드백 8초를 보장한다 (#25)")
  void recoversExpiredOpenQuestion() {
    StartQuizResponse started = startQuiz(10, 20);
    scheduler.reset();
    clock.setTo(T0.plusSeconds(50));

    recovery.recoverRunningQuizzes();

    RunQuestion first = runQuestions.findById(started.firstRunQuestionId()).orElseThrow();
    assertThat(first.isClosed()).isTrue();
    assertThat(first.getClosedAt()).isEqualTo(T0.plusSeconds(11));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(58));
    // 즉시 마감 직후 다시 복구해도 기록용 closedAt 때문에 피드백이 조기에 끝나지 않는다.
    recovery.recoverRunningQuizzes();
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(58));
    scheduler.runAll();
    assertThat(runStatus(started.runId())).isEqualTo("FINISHED");
  }

  @Test
  @DisplayName("마감 이벤트의 메모리가 없어도 DB closedAt + 8초에 다음 문항을 예약한다 (#25)")
  void recoversRemainingFeedbackFromDatabase() {
    StartQuizResponse started = startQuiz(10, 20);
    loseScheduleDuringFeedback(started, T0.plusSeconds(5));
    clock.setTo(T0.plusSeconds(6));

    recovery.recoverRunningQuizzes();

    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(13));
    scheduler.runNext();
    RunQuestion next = runQuestions.findByQuizRunIdOrderByOrderNoAsc(started.runId()).get(1);
    assertThat(next.isOpen()).isTrue();
    assertThat(next.getOpenedAt()).isEqualTo(T0.plusSeconds(13));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(34));
  }

  @Test
  @DisplayName("피드백 종료 시각이 지났으면 다음 문항을 지금 열고 그 문항의 제한 시간은 온전히 준다 (#25)")
  void recoversOverdueFeedbackWithoutSkippingNextQuestion() {
    StartQuizResponse started = startQuiz(10, 20);
    loseScheduleDuringFeedback(started, T0.plusSeconds(5));
    clock.setTo(T0.plusSeconds(30));

    recovery.recoverRunningQuizzes();

    RunQuestion next = runQuestions.findByQuizRunIdOrderByOrderNoAsc(started.runId()).get(1);
    assertThat(next.getOpenedAt()).isEqualTo(T0.plusSeconds(30));
    assertThat(next.getClosesAt()).isEqualTo(T0.plusSeconds(50));
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(51));
  }

  @Test
  @DisplayName("마지막 문항 피드백을 복구하면 남은 시간 뒤 결과를 한 번 발행한다 (#25)")
  void recoversLastFeedbackAndFinishesOnce() {
    StartQuizResponse started = startQuiz(10);
    loseScheduleDuringFeedback(started, T0.plusSeconds(5));
    clock.setTo(T0.plusSeconds(6));

    recovery.recoverRunningQuizzes();

    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(13));
    scheduler.runNext();
    recovery.recoverRunningQuizzes();
    assertThat(runStatus(started.runId())).isEqualTo("FINISHED");
    assertThat(scheduler.pendingCount()).isZero();
    assertThat(sentMessageTypes()).containsExactly(QuestionOpenedMessage.class, QuizFinishedMessage.class);
  }

  @Test
  @DisplayName("마지막 피드백도 지난 회차는 복구 즉시 DB에 FINISHED로 저장하고 결과를 발행한다 (#25)")
  void recoversOverdueResultImmediately() {
    StartQuizResponse started = startQuiz(10);
    loseScheduleDuringFeedback(started, T0.plusSeconds(5));
    clock.setTo(T0.plusSeconds(30));

    recovery.recoverRunningQuizzes();

    assertThat(runStatus(started.runId())).isEqualTo("FINISHED");
    assertThat(scheduler.pendingCount()).isZero();
    assertThat(sentMessageTypes()).containsExactly(QuestionOpenedMessage.class, QuizFinishedMessage.class);
  }

  @Test
  @DisplayName("과거 복구 후보가 중단된 뒤 새 회차가 시작되면 과거 후보를 버리고 새 예약만 유지한다 (#25)")
  void staleCandidateDoesNotReplaceNewRunSchedule() {
    StartQuizResponse old = startQuiz(10);
    var candidate = new QuizRecoveryReader.RunningQuiz(roomId, old.runId());
    quizCoreService.abortQuiz(roomId, old.runId(), professor.getId());
    StartQuizResponse current = startQuiz(20);

    locks.executeWithLock(roomId, () -> assertThat(recoveryReader.read(candidate)).isEmpty());
    recovery.recoverRunningQuizzes();

    assertThat(scheduler.pendingTimes()).containsExactly(current.closesAt().plusSeconds(1));
    assertThat(scheduler.pendingCount()).isOne();
    assertThat(runStatus(old.runId())).isEqualTo("ABORTED");
  }

  @Test
  @DisplayName("수업을 종료하면 복구한 예약을 취소하고 과거 후보 재조회도 빈 값이다 (#25)")
  void roomClosureCancelsRecoveredSchedule() {
    StartQuizResponse started = startQuiz(10);
    scheduler.reset();
    recovery.recoverRunningQuizzes();
    roomManagement.close(roomId, professor.getId());

    recovery.recoverRunningQuizzes();

    assertThat(runStatus(started.runId())).isEqualTo("ABORTED");
    assertThat(scheduler.pendingCount()).isZero();
    locks.executeWithLock(roomId, () -> assertThat(recoveryReader.read(
        new QuizRecoveryReader.RunningQuiz(roomId, started.runId()))).isEmpty());
  }

  /** DB에 마감만 남고 예약·마감 이벤트 캐시는 없어진 재시작 상황을 만든다. */
  private void loseScheduleDuringFeedback(StartQuizResponse started, Instant closedAt) {
    scheduler.reset();
    jdbc.update("UPDATE run_questions SET status = 'CLOSED', closed_at = ? WHERE id = ?",
        Timestamp.from(closedAt), started.firstRunQuestionId());
  }

  @Test
  @DisplayName("허용 마감 시각에 마지막 답과 마감 작업이 경합해도 QUESTION_CLOSED는 한 번만 발행된다 (#28)")
  void lastAnswerRacingDeadlineClosesOnlyOnce() throws Exception {
    var started = startQuiz(10, 20);
    Long participantId = joinAsStudent();
    Long choiceId = runChoices.findByRunQuestionIdOrderByOrderNoAsc(started.firstRunQuestionId()).getFirst().getId();
    org.mockito.Mockito.when(presence.getOnlineParticipantIds(roomId)).thenReturn(Set.of(participantId));
    clock.setTo(T0.plusSeconds(11));
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var answer = workers.submit(() -> {
        awaitRace(start);
        try {
          answerService.submitAnswer(roomId, participantId, new SubmitAnswerRequest(started.firstRunQuestionId(), choiceId));
        } catch (BusinessException error) {
          assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CLOSED);
        }
      });
      var timeout = workers.submit(() -> {
        awaitRace(start);
        quizCoreService.closeQuestion(roomId, started.firstRunQuestionId());
      });
      start.countDown();
      answer.get(5, TimeUnit.SECONDS);
      timeout.get(5, TimeUnit.SECONDS);
    }
    assertThat(runQuestions.findById(started.firstRunQuestionId()).orElseThrow().isClosed()).isTrue();
    assertThat(sentMessageTypes()).filteredOn(QuestionClosedMessage.class::equals).hasSize(1);
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(11), T0.plusSeconds(19));
    scheduler.runNext(); // 원래 마감 예약도 중복 마감·예약을 만들지 않는다.
    assertThat(scheduler.pendingTimes()).containsExactly(T0.plusSeconds(19));
  }

  @Test
  @DisplayName("첫 문항은 학생 준비 중 답을 받지 않고 준비가 끝난 뒤 제한시간을 온전히 제공한다")
  void firstQuestionHasServerControlledPreparation() {
    var started = startQuiz(10);
    var question = runQuestions.findById(started.firstRunQuestionId()).orElseThrow();
    assertThat(question.getOpenedAt()).isEqualTo(T0);
    assertThat(started.closesAt()).isEqualTo(T0.plusSeconds(10));
    Long participantId = joinAsStudent();
    Long choiceId = runChoices.findByRunQuestionIdOrderByOrderNoAsc(question.getId()).getFirst().getId();
    assertThatThrownBy(() -> answerService.submitAnswer(roomId, participantId,
        new SubmitAnswerRequest(question.getId(), choiceId)))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CLOSED));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answers WHERE run_question_id = ?",
        Integer.class, question.getId())).isZero();
    clock.setTo(T0);
    answerService.submitAnswer(roomId, participantId, new SubmitAnswerRequest(question.getId(), choiceId));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answers WHERE run_question_id = ?",
        Integer.class, question.getId())).isOne();
  }

  private void awaitRace(CountDownLatch start) {
    try {
      if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Race did not start");
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }

  /** 주어진 제한시간(초)의 객관식 문항들로 세트를 만들고 T0에 퀴즈를 시작한다. */
  private StartQuizResponse startQuiz(int... timeLimits) {
    Long setId = setService.create(new QuestionSetCurrentUser(professor.getId(), "PROFESSOR", professor.getName()),
        new CreateQuestionSetRequest("스택과 큐", null, Visibility.PRIVATE)).id();
    for (int i = 0; i < timeLimits.length; i++) {
      questionService.add(setId, professor.getId(), new QuestionWriteRequest(QuestionType.MULTIPLE_CHOICE,
          (i + 1) + "번 문제", timeLimits[i], List.of(new ChoiceRequest("정답", true), new ChoiceRequest("오답", false))));
    }
    return quizCoreService.startQuiz(roomId, new StartQuizRequest(setId), professor.getId());
  }

  /** 학생을 방 참여자로 넣고 참여자 ID를 돌려준다. 학생 입장 서비스가 따로 없어 SQL로 넣는다. */
  private Long joinAsStudent() {
    jdbc.update("INSERT INTO room_participants (room_id, user_id, nickname, joined_at) VALUES (?, ?, ?, ?)",
        roomId, student.getId(), "익명1", Timestamp.from(Instant.now()));
    return jdbc.queryForObject("SELECT id FROM room_participants WHERE room_id = ? AND user_id = ?",
        Long.class, roomId, student.getId());
  }

  private User user(Role role, String name) {
    return users.saveAndFlush(User.create(UUID.randomUUID() + "@test.invalid", "test-only", name,
        role == Role.STUDENT ? UUID.randomUUID().toString().substring(0, 8) : null, role));
  }

  private String runStatus(Long runId) {
    return jdbc.queryForObject("SELECT status FROM quiz_runs WHERE id = ?", String.class, runId);
  }

  /** 이 방의 퀴즈 채널로 보낸 메시지들의 종류(보낸 순서대로). */
  private List<Class<?>> sentMessageTypes() {
    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(messaging, atLeastOnce()).convertAndSend(eq("/topic/rooms/" + roomId + "/quiz"), sent.capture());
    return sent.getAllValues().stream().<Class<?>>map(Object::getClass).toList();
  }
}
