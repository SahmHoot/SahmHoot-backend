package com.sahmhoot.quiz.service;

import com.sahmhoot.quiz.exception.BusinessException;
import com.sahmhoot.quiz.exception.ErrorCode;
import com.sahmhoot.quiz.dto.QuizResultResponse;
import com.sahmhoot.quiz.dto.StartQuizRequest;
import com.sahmhoot.quiz.dto.StartQuizResponse;
import com.sahmhoot.quiz.dto.message.QuestionClosedMessage;
import com.sahmhoot.quiz.dto.message.QuestionOpenedMessage;
import com.sahmhoot.quiz.dto.message.QuizCanceledMessage;
import com.sahmhoot.quiz.dto.message.QuizFinishedMessage;
import com.sahmhoot.quiz.dto.message.RoomWaitingMessage;
import com.sahmhoot.quiz.dto.message.RunChoiceDetail;
import com.sahmhoot.quiz.entity.QuizRun;
import com.sahmhoot.quiz.entity.QuizRunStatus;
import com.sahmhoot.quiz.entity.RunChoice;
import com.sahmhoot.quiz.entity.RunQuestion;
import com.sahmhoot.quiz.entity.RunQuestionStatus;
import com.sahmhoot.quiz.event.QuizStateChangedEvent;
import com.sahmhoot.quiz.repository.QuizRunRepository;
import com.sahmhoot.quiz.repository.RunChoiceRepository;
import com.sahmhoot.quiz.repository.RunQuestionRepository;
import com.sahmhoot.quiz.service.port.QuestionSetPort;
import com.sahmhoot.quiz.service.port.QuestionSetSnapshot;
import com.sahmhoot.quiz.service.port.RoomPort;
import com.sahmhoot.quiz.service.port.RoomSnapshot;
import com.sahmhoot.quiz.service.port.RoomStatus;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 1. Quiz Core 도메인의 트랜잭션 전담 서비스.
 * Spring AOP 프록시를 통해 @Transactional 경계를 정상 보장하며,
 * RoomLockManager 잠금 안에서 호출되어 "잠금 -> 트랜잭션 커밋 -> 잠금 해제" 구조를 달성한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuizCoreTxService {

  private final QuizRunRepository quizRunRepository;
  private final RunQuestionRepository runQuestionRepository;
  private final RunChoiceRepository runChoiceRepository;
  private final QuizResultService quizResultService;
  private final RoomPort roomPort;
  private final QuestionSetPort questionSetPort;
  private final ApplicationEventPublisher eventPublisher;
  /** 현재 시각을 읽는 시계. 운영은 진짜 UTC 시계, 테스트는 가짜 시계가 들어온다({@code QuizClockConfig}). */
  private final Clock clock;
  private final RunQuestionImageService images;

  /**
   * 퀴즈 시작 트랜잭션.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public StartQuizResponse startQuiz(Long roomId, StartQuizRequest request, Long hostUserId) {
    RoomSnapshot room = getRoomOwnedBy(roomId, hostUserId);
    if (room.status() == RoomStatus.CLOSED) {
      throw new BusinessException(ErrorCode.ROOM_CLOSED);
    }
    if (room.status() != RoomStatus.OPEN || quizRunRepository.existsByRoomIdAndStatus(roomId, QuizRunStatus.RUNNING)) {
      throw new BusinessException(ErrorCode.QUIZ_ALREADY_RUNNING);
    }

    // Lock the source before inserting the run, which takes a foreign-key lock on the set.
    questionSetPort.lockForQuizStart(request.questionSetId());
    validateQuestionSetOwner(request.questionSetId(), hostUserId);
    QuizRun quizRun = createQuizRun(roomId, request.questionSetId());
    roomPort.updateStatus(roomId, RoomStatus.PLAYING);
    StartQuizResponse response = copyQuestionsAndOpenFirst(quizRun);

    log.info("Started quiz runId={} for roomId={}, totalQuestions={}", quizRun.getId(), roomId, response.totalQuestions());
    return response;
  }

  /**
   * 퀴즈 중단 트랜잭션.
   */
  @Transactional
  public void abortQuiz(Long roomId, Long runId, Long hostUserId) {
    getRoomOwnedBy(roomId, hostUserId);

    QuizRun quizRun = quizRunRepository.findByIdAndRoomId(runId, roomId)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUIZ_RUN_NOT_FOUND));

    if (!quizRun.isRunning()) {
      throw new BusinessException(ErrorCode.QUIZ_NOT_RUNNING);
    }

    Instant now = Instant.now(clock);
    quizRun.abort(now);
    quizRunRepository.save(quizRun);

    // 진행 중이던 열린 문항도 마감 처리하여 더 이상 답변을 받지 않음
    runQuestionRepository.findFirstByQuizRunIdAndStatus(runId, RunQuestionStatus.OPEN)
        .ifPresent(q -> {
          q.close(now);
          runQuestionRepository.save(q);
        });

    // 방 상태를 OPEN(대기)으로 복귀
    roomPort.updateStatus(roomId, RoomStatus.OPEN);
    eventPublisher.publishEvent(new QuizStateChangedEvent(roomId, QuizCanceledMessage.of(runId, now)));

    log.info("Aborted quiz runId={} for roomId={}", runId, roomId);
  }

  /**
   * 결과 닫기 / 대기로 복귀 트랜잭션.
   */
  @Transactional
  public void closeResult(Long roomId, Long hostUserId) {
    RoomSnapshot room = getRoomOwnedBy(roomId, hostUserId);

    QuizRun latestRun = quizRunRepository.findTopByRoomIdOrderByIdDesc(roomId)
        .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_SHOWING_RESULT));

    // 방이 PLAYING이고 최신 회차가 FINISHED인 상태여야 함
    if (room.status() != RoomStatus.PLAYING || !latestRun.isFinished()) {
      throw new BusinessException(ErrorCode.ROOM_NOT_SHOWING_RESULT);
    }

    // 방 상태를 OPEN(대기)으로 복귀
    roomPort.updateStatus(roomId, RoomStatus.OPEN);
    eventPublisher.publishEvent(new QuizStateChangedEvent(roomId, RoomWaitingMessage.of(Instant.now(clock))));
    log.info("Closed quiz result for roomId={}, runId={}, returned to OPEN", roomId, latestRun.getId());
  }

  /**
   * 문항 마감 트랜잭션.
   * 실시간 규격: 마지막 문항이어도 즉시 FINISHED로 가지 않고 QUESTION_CLOSED(isLast=true) 처리 후 정답 공개 연출·문제 확인 8초를 둔다.
   */
  @Transactional
  public CloseQuestionResult closeQuestion(Long roomId, Long runQuestionId) {
    RunQuestion question = runQuestionRepository.findById(runQuestionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUESTION_NOT_FOUND));

    QuizRun quizRun = question.getQuizRun();
    if (!quizRun.getRoomId().equals(roomId)) {
      throw new BusinessException(ErrorCode.QUESTION_NOT_FOUND);
    }

    // 중단되었거나 이미 종료된 회차의 지연 작업 무시
    if (!quizRun.isRunning() || !question.isOpen()) {
      return CloseQuestionResult.ignored();
    }

    Instant now = Instant.now(clock);
    Instant maxAllowed = question.getClosesAt() != null ? question.getClosesAt().plusSeconds(1) : now;
    Instant actualClosedAt = now.isBefore(maxAllowed) ? now : maxAllowed;
    question.close(actualClosedAt);
    runQuestionRepository.save(question);

    log.info("Closed runQuestionId={} at {}", runQuestionId, actualClosedAt);

    List<RunQuestion> allQuestions = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(quizRun.getId());
    int currentIndex = findQuestionIndex(allQuestions, question.getId());
    boolean isLast = (currentIndex == allQuestions.size() - 1);
    Integer nextOrderNo = !isLast
        ? allQuestions.get(currentIndex + 1).getOrderNo()
        : null;

    // 정답 공개 연출 3초와 기존 문제 확인 5초는 실제로 닫은 지금부터 센다. 기록용 actualClosedAt(최대 closesAt + 1초)에서 세면
    // 마감 예약이 늦게 실행됐을 때 이미 지난 시각이 되어 다음 문항이 피드백 없이 바로 열린다(#23).
    Instant nextOpensAt = now.plusSeconds(QuizTiming.FEEDBACK_SECONDS);
    CloseQuestionResult result = CloseQuestionResult.closed(
        quizRun.getId(),
        question.getId(),
        findCorrectChoiceId(question.getId()),
        isLast,
        nextOrderNo,
        nextOpensAt,
        actualClosedAt
    );
    eventPublisher.publishEvent(new QuizStateChangedEvent(roomId, QuestionClosedMessage.of(
        result.runId(), result.runQuestionId(), result.correctChoiceId(), result.isLast(),
        result.nextOpensAt(), now)));
    return result;
  }

  /**
   * 퀴즈 종료 및 결과 집계 트랜잭션.
   * 후속 스케줄러 연동 시 마지막 문항의 정답 확인·카운트다운 뒤 호출한다.
   */
  @Transactional
  public QuizResultResponse finishQuiz(Long roomId, Long runId) {
    QuizRun quizRun = quizRunRepository.findByIdAndRoomId(runId, roomId)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUIZ_RUN_NOT_FOUND));

    if (!quizRun.isRunning()) {
      return null;
    }

    List<RunQuestion> questions = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(runId);
    if (questions.isEmpty() || questions.stream().anyMatch(question -> !question.isClosed())) {
      return null;
    }

    Instant now = Instant.now(clock);
    quizRun.finish(now);
    quizRunRepository.save(quizRun);

    // rooms.status는 결과 화면 동안 PLAYING 유지 (실시간 규격 120행)
    QuizResultResponse result = quizResultService.aggregateResult(quizRun.getId());
    eventPublisher.publishEvent(new QuizStateChangedEvent(roomId, QuizFinishedMessage.of(runId, result, now)));
    log.info("Finished quiz runId={} for roomId={}, result aggregated", runId, roomId);
    return result;
  }

  /**
   * 다음 문항 열기 트랜잭션.
   * 실제로 열었으면 마감 예약에 쓸 문항 ID와 closesAt을, 아무것도 하지 않았으면 ignored()를 돌려준다.
   */
  @Transactional
  public OpenQuestionResult openQuestion(Long roomId, Long runId, int orderNo) {
    QuizRun quizRun = quizRunRepository.findByIdAndRoomId(runId, roomId)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUIZ_RUN_NOT_FOUND));

    if (!quizRun.isRunning()) {
      return OpenQuestionResult.ignored();
    }

    RunQuestion question = runQuestionRepository.findByQuizRunIdAndOrderNo(runId, orderNo)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUESTION_NOT_FOUND));

    if (!question.isReady()) {
      return OpenQuestionResult.ignored();
    }

    List<RunQuestion> questions = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(runId);
    int questionIndex = findQuestionIndex(questions, question.getId());
    if (questions.stream().anyMatch(RunQuestion::isOpen)
        || questions.subList(0, questionIndex).stream().anyMatch(previous -> !previous.isClosed())) {
      return OpenQuestionResult.ignored();
    }

    Instant now = Instant.now(clock);
    Instant closesAt = closesAtFrom(now, question.getTimeLimitSeconds());
    question.open(now, closesAt);
    runQuestionRepository.save(question);
    publishQuestionOpened(quizRun, question, questionIndex + 1, questions.size());
    log.info("Opened runQuestionId={} (orderNo={}) until {}", question.getId(), orderNo, closesAt);
    return OpenQuestionResult.opened(question.getId(), closesAt);
  }

  private RoomSnapshot getRoomOwnedBy(Long roomId, Long hostUserId) {
    // 방 모듈은 "없음"만 알려 주고, 어떤 오류로 응답할지는 퀴즈가 정한다.
    RoomSnapshot room = roomPort.findRoom(roomId)
        .orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    if (!room.hostId().equals(hostUserId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return room;
  }

  private void validateQuestionSetOwner(Long questionSetId, Long hostUserId) {
    // 세트 모듈은 "없음"만 알려 주고, 어떤 오류로 응답할지는 퀴즈가 정한다.
    QuestionSetSnapshot questionSet = questionSetPort.findQuestionSet(questionSetId)
        .orElseThrow(() -> new BusinessException(ErrorCode.QUESTION_SET_NOT_FOUND));
    if (!questionSet.hostId().equals(hostUserId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN, "자신이 작성한 문제 세트만 선택할 수 있습니다.");
    }
  }

  private QuizRun createQuizRun(Long roomId, Long questionSetId) {
    QuizRun quizRun = QuizRun.builder()
        .roomId(roomId)
        .questionSetId(questionSetId)
        .status(QuizRunStatus.RUNNING)
        .startedAt(Instant.now(clock))
        .build();
    return quizRunRepository.saveAndFlush(quizRun);
  }

  private StartQuizResponse copyQuestionsAndOpenFirst(QuizRun quizRun) {
    questionSetPort.copyQuestionsToQuizRun(quizRun.getQuestionSetId(), quizRun.getId());
    List<RunQuestion> questions = runQuestionRepository.findByQuizRunIdOrderByOrderNoAsc(quizRun.getId());
    if (questions.isEmpty()) {
      throw new BusinessException(ErrorCode.EMPTY_QUESTION_SET);
    }

    RunQuestion firstQuestion = questions.getFirst();
    // 첫 문항의 제한시간 앞에 학생 시작 연출을 위한 준비 시간을 확보한다.
    Instant openedAt = Instant.now(clock).plusSeconds(3);
    Instant closesAt = closesAtFrom(openedAt, firstQuestion.getTimeLimitSeconds());
    firstQuestion.open(openedAt, closesAt);
    runQuestionRepository.save(firstQuestion);
    publishQuestionOpened(quizRun, firstQuestion, 1, questions.size());
    return new StartQuizResponse(quizRun.getId(), questions.size(), firstQuestion.getId(), closesAt);
  }

  /**
   * 문항 마감 시각. 여는 시각 + 제한시간을 초 단위로 올림한다(#23).
   * closes_at 컬럼(datetime)은 초 미만을 반올림해 저장하므로, 소수점이 남으면 학생에게 보낸 마감 시각·
   * 마감 예약 시각과 DB로 하는 답 검증 시각이 최대 0.5초 어긋난다. 올림이라 제한시간이 줄지는 않는다.
   */
  private Instant closesAtFrom(Instant openedAt, int timeLimitSeconds) {
    Instant closesAt = openedAt.plus(Duration.ofSeconds(timeLimitSeconds));
    Instant wholeSeconds = closesAt.truncatedTo(ChronoUnit.SECONDS);
    return wholeSeconds.equals(closesAt) ? closesAt : wholeSeconds.plusSeconds(1);
  }

  private int findQuestionIndex(List<RunQuestion> questions, Long questionId) {
    for (int i = 0; i < questions.size(); i++) {
      if (questions.get(i).getId().equals(questionId)) {
        return i;
      }
    }
    throw new IllegalStateException("Question is missing from its quiz run: " + questionId);
  }

  private void publishQuestionOpened(QuizRun quizRun, RunQuestion question, int questionNo, int totalQuestions) {
    List<RunChoiceDetail> choices = runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(question.getId())
        .stream()
        .map(choice -> new RunChoiceDetail(choice.getId(), choice.getOrderNo(), choice.getContent()))
        .toList();
    QuestionOpenedMessage message = QuestionOpenedMessage.of(
        quizRun.getId(), question.getId(), questionNo, totalQuestions, question.getType(), question.getContent(),
        question.getTimeLimitSeconds(), question.getClosesAt(), choices, Instant.now(clock),
        images.currentImage(quizRun.getRoomId(), quizRun.getId(), question.getId()));
    eventPublisher.publishEvent(new QuizStateChangedEvent(quizRun.getRoomId(), message));
  }

  private Long findCorrectChoiceId(Long questionId) {
    return runChoiceRepository.findByRunQuestionIdOrderByOrderNoAsc(questionId).stream()
        .filter(RunChoice::isCorrect)
        .map(RunChoice::getId)
        .findFirst()
        .orElse(null);
  }
}
