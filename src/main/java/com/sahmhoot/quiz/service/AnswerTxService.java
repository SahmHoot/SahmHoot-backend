package com.sahmhoot.quiz.service;

import com.sahmhoot.quiz.exception.BusinessException;
import com.sahmhoot.quiz.exception.ErrorCode;
import com.sahmhoot.quiz.dto.SubmitAnswerRequest;
import com.sahmhoot.quiz.entity.Answer;
import com.sahmhoot.quiz.entity.RunChoice;
import com.sahmhoot.quiz.entity.RunQuestion;
import com.sahmhoot.quiz.entity.QuizRun;
import com.sahmhoot.quiz.entity.RunQuestionStatus;
import com.sahmhoot.quiz.repository.AnswerRepository;
import com.sahmhoot.quiz.repository.QuizRunRepository;
import com.sahmhoot.quiz.repository.RunChoiceRepository;
import com.sahmhoot.quiz.repository.RunQuestionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 5. Answer 도메인의 트랜잭션 전담 서비스.
 * Spring AOP 프록시를 통해 @Transactional 경계를 정상 보장하며,
 * RoomLockManager 잠금 안에서 호출되어 "잠금 -> 트랜잭션 커밋 -> 잠금 해제" 구조를 달성한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerTxService {

  private final AnswerRepository answerRepository;
  private final RunQuestionRepository runQuestionRepository;
  private final RunChoiceRepository runChoiceRepository;
  private final QuizRunRepository quizRunRepository;
  /** 현재 시각을 읽는 시계. 운영은 진짜 UTC 시계, 테스트는 가짜 시계가 들어온다({@code QuizClockConfig}). */
  private final Clock clock;

  /**
   * 답변 제출/수정 트랜잭션.
   */
  @Transactional
  public SubmitAnswerTxResult submitAnswer(
      Long roomId,
      Long participantId,
      SubmitAnswerRequest request,
      Set<Long> onlineParticipantIds
  ) {
    RunQuestion question = runQuestionRepository.findById(request.runQuestionId())
        .orElseThrow(() -> new BusinessException(ErrorCode.QUESTION_NOT_FOUND));

    Instant now = Instant.now(clock);
    validateAnswerWindow(question, roomId, now);

    RunChoice choice = runChoiceRepository.findByIdAndRunQuestionId(request.choiceId(), question.getId())
        .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED, "해당 문항의 선택지가 아닙니다."));

    saveOrUpdateAnswer(question, participantId, choice, now);

    long answeredCount = answerRepository.countByRunQuestionId(question.getId());
    boolean shouldClose = hasEveryOnlineParticipantAnswered(question.getId(), onlineParticipantIds);

    return new SubmitAnswerTxResult(question.getId(), (int) answeredCount, shouldClose);
  }

  @Transactional(readOnly = true)
  public long countAnswered(Long runQuestionId) {
    return answerRepository.countByRunQuestionId(runQuestionId);
  }

  @Transactional(readOnly = true)
  public Optional<Long> findFullyAnsweredQuestion(Long roomId, Set<Long> onlineParticipantIds) {
    if (onlineParticipantIds.isEmpty()) return Optional.empty();
    return quizRunRepository.findTopByRoomIdOrderByIdDesc(roomId).filter(QuizRun::isRunning)
        .flatMap(run -> runQuestionRepository.findFirstByQuizRunIdAndStatus(run.getId(), RunQuestionStatus.OPEN))
        .filter(question -> hasEveryOnlineParticipantAnswered(question.getId(), onlineParticipantIds))
        .map(RunQuestion::getId);
  }

  private void validateAnswerWindow(RunQuestion question, Long roomId, Instant now) {
    if (!question.getQuizRun().getRoomId().equals(roomId)) {
      throw new BusinessException(ErrorCode.QUESTION_NOT_FOUND);
    }
    if (!question.getQuizRun().isRunning()) {
      throw new BusinessException(ErrorCode.QUESTION_CLOSED);
    }

    if (!question.isOpen() || question.getClosedAt() != null || question.getClosesAt() == null) {
      throw new BusinessException(ErrorCode.QUESTION_CLOSED);
    }

    // QUESTION_OPENED로 준비 시각을 미리 알리더라도 실제 풀이 시작 전에는 답을 받지 않는다.
    if (question.getOpenedAt() != null && now.isBefore(question.getOpenedAt())) {
      throw new BusinessException(ErrorCode.QUESTION_CLOSED);
    }

    // 06 규격 5절: 마감 예정 시각이 있는 문항만 closes_at + 1초까지 답을 받는다.
    Instant lastAcceptedAt = question.getClosesAt().plusSeconds(1);
    if (now.isAfter(lastAcceptedAt)) {
      throw new BusinessException(ErrorCode.QUESTION_CLOSED);
    }
  }

  private boolean hasEveryOnlineParticipantAnswered(Long runQuestionId, Set<Long> onlineParticipantIds) {
    if (onlineParticipantIds.isEmpty()) {
      return false;
    }

    // 전체 답변 수에는 접속을 끊은 참가자도 포함될 수 있다.
    long onlineAnsweredCount = answerRepository.countByRunQuestionIdAndParticipantIdIn(
        runQuestionId, onlineParticipantIds);
    return onlineAnsweredCount == onlineParticipantIds.size();
  }

  private void saveOrUpdateAnswer(RunQuestion question, Long participantId, RunChoice choice, Instant now) {
    Optional<Answer> existingAnswer = answerRepository.findByRunQuestionIdAndParticipantId(
        question.getId(), participantId);
    if (existingAnswer.isPresent()) {
      Answer answer = existingAnswer.get();
      answer.updateChoice(choice, now);
      answerRepository.save(answer);
      log.info("Updated answer: participantId={}, runQuestionId={}, choiceId={}",
          participantId, question.getId(), choice.getId());
      return;
    }

    Answer newAnswer = Answer.builder()
        .runQuestion(question)
        .participantId(participantId)
        .runChoice(choice)
        .submittedAt(now)
        .updatedAt(now)
        .build();
    answerRepository.save(newAnswer);
    log.info("Saved new answer: participantId={}, runQuestionId={}, choiceId={}",
        participantId, question.getId(), choice.getId());
  }
}
