package com.sahmhoot.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.sahmhoot.quiz.exception.BusinessException;
import com.sahmhoot.quiz.exception.ErrorCode;
import com.sahmhoot.quiz.dto.SubmitAnswerRequest;
import com.sahmhoot.quiz.entity.Answer;
import com.sahmhoot.quiz.entity.QuizRun;
import com.sahmhoot.quiz.entity.QuizRunStatus;
import com.sahmhoot.quiz.entity.RunChoice;
import com.sahmhoot.quiz.entity.RunQuestion;
import com.sahmhoot.quiz.entity.RunQuestionStatus;
import com.sahmhoot.quiz.repository.AnswerRepository;
import com.sahmhoot.quiz.repository.QuizRunRepository;
import com.sahmhoot.quiz.repository.RunChoiceRepository;
import com.sahmhoot.quiz.repository.RunQuestionRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AnswerTxServiceTest {

  @Mock
  private AnswerRepository answerRepository;

  @Mock
  private RunQuestionRepository runQuestionRepository;

  @Mock
  private RunChoiceRepository runChoiceRepository;

  @Mock
  private QuizRunRepository quizRunRepository;

  /** 테스트 시작 시각에 멈춘 시계. 서비스가 읽는 "지금"이 실행 중에 바뀌지 않는다. */
  private final Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);

  private AnswerTxService answerTxService;

  @BeforeEach
  void setUp() {
    answerTxService = new AnswerTxService(
        answerRepository,
        runQuestionRepository,
        runChoiceRepository,
        quizRunRepository,
        clock
    );
  }

  @Test
  @DisplayName("오프라인 참가자의 기존 답이 있어도 접속 중인 전원이 답하기 전에는 마감하지 않는다")
  void submitAnswer_firstTime_savesNewAnswer() {
    Long roomId = 42L;
    Long participantId = 900L;
    Long runQuestionId = 812L;
    Long choiceId = 3001L;

    QuizRun quizRun = QuizRun.builder()
        .id(77L)
        .roomId(roomId)
        .status(QuizRunStatus.RUNNING)
        .build();

    RunQuestion question = RunQuestion.builder()
        .id(runQuestionId)
        .quizRun(quizRun)
        .status(RunQuestionStatus.OPEN)
        .closesAt(Instant.now().plusSeconds(10))
        .build();

    RunChoice choice = RunChoice.builder()
        .id(choiceId)
        .runQuestion(question)
        .content("보기 1")
        .orderNo(1)
        .correct(true)
        .build();

    given(runQuestionRepository.findById(runQuestionId)).willReturn(Optional.of(question));
    given(runChoiceRepository.findByIdAndRunQuestionId(choiceId, runQuestionId)).willReturn(Optional.of(choice));
    given(answerRepository.findByRunQuestionIdAndParticipantId(runQuestionId, participantId))
        .willReturn(Optional.empty());
    given(answerRepository.countByRunQuestionId(runQuestionId)).willReturn(2L);
    given(answerRepository.countByRunQuestionIdAndParticipantIdIn(runQuestionId, Set.of(participantId, 901L)))
        .willReturn(1L);

    SubmitAnswerTxResult result = answerTxService.submitAnswer(
        roomId,
        participantId,
        new SubmitAnswerRequest(runQuestionId, choiceId),
        Set.of(participantId, 901L)
    );

    assertThat(result.runQuestionId()).isEqualTo(runQuestionId);
    assertThat(result.answeredCount()).isEqualTo(2);
    assertThat(result.shouldClose()).isFalse();

    verify(answerRepository).save(any(Answer.class));
  }

  @Test
  @DisplayName("전체 응답 수가 접속자 수보다 적으면 접속자 응답 수를 조회하지 않고 마감하지 않는다")
  void submitAnswer_fewerAnswersThanOnline_skipsOnlineCount() {
    Long runQuestionId = 812L;
    QuizRun quizRun = QuizRun.builder().id(77L).roomId(42L).status(QuizRunStatus.RUNNING).build();
    RunQuestion question = RunQuestion.builder()
        .id(runQuestionId)
        .quizRun(quizRun)
        .status(RunQuestionStatus.OPEN)
        .closesAt(Instant.now().plusSeconds(10))
        .build();
    RunChoice choice = RunChoice.builder().id(3001L).runQuestion(question).content("보기 1").orderNo(1).correct(true).build();

    given(runQuestionRepository.findById(runQuestionId)).willReturn(Optional.of(question));
    given(runChoiceRepository.findByIdAndRunQuestionId(3001L, runQuestionId)).willReturn(Optional.of(choice));
    given(answerRepository.findByRunQuestionIdAndParticipantId(runQuestionId, 900L)).willReturn(Optional.empty());
    given(answerRepository.countByRunQuestionId(runQuestionId)).willReturn(2L);

    SubmitAnswerTxResult result = answerTxService.submitAnswer(
        42L, 900L, new SubmitAnswerRequest(runQuestionId, 3001L), Set.of(900L, 901L, 902L));

    assertThat(result.answeredCount()).isEqualTo(2);
    assertThat(result.shouldClose()).isFalse();
    verify(answerRepository, never()).countByRunQuestionIdAndParticipantIdIn(any(), any());
  }

  @Test
  @DisplayName("참가자가 기존 답변을 변경하면 수정(updateChoice)하고 덮어쓴다")
  void submitAnswer_existingAnswer_updatesChoice() {
    Long roomId = 42L;
    Long participantId = 900L;
    Long runQuestionId = 812L;
    Long oldChoiceId = 3001L;
    Long newChoiceId = 3002L;

    QuizRun quizRun = QuizRun.builder()
        .id(77L)
        .roomId(roomId)
        .status(QuizRunStatus.RUNNING)
        .build();

    RunQuestion question = RunQuestion.builder()
        .id(runQuestionId)
        .quizRun(quizRun)
        .status(RunQuestionStatus.OPEN)
        .closesAt(Instant.now().plusSeconds(10))
        .build();

    RunChoice oldChoice = RunChoice.builder().id(oldChoiceId).runQuestion(question).build();
    RunChoice newChoice = RunChoice.builder().id(newChoiceId).runQuestion(question).build();

    Answer existingAnswer = Answer.builder()
        .id(501L)
        .runQuestion(question)
        .participantId(participantId)
        .runChoice(oldChoice)
        .submittedAt(Instant.now().minusSeconds(5))
        .updatedAt(Instant.now().minusSeconds(5))
        .build();

    given(runQuestionRepository.findById(runQuestionId)).willReturn(Optional.of(question));
    given(runChoiceRepository.findByIdAndRunQuestionId(newChoiceId, runQuestionId)).willReturn(Optional.of(newChoice));
    given(answerRepository.findByRunQuestionIdAndParticipantId(runQuestionId, participantId))
        .willReturn(Optional.of(existingAnswer));
    given(answerRepository.countByRunQuestionId(runQuestionId)).willReturn(1L);
    given(answerRepository.countByRunQuestionIdAndParticipantIdIn(runQuestionId, Set.of(participantId)))
        .willReturn(1L);

    SubmitAnswerTxResult result = answerTxService.submitAnswer(
        roomId,
        participantId,
        new SubmitAnswerRequest(runQuestionId, newChoiceId),
        Set.of(participantId)
    );

    assertThat(existingAnswer.getRunChoice().getId()).isEqualTo(newChoiceId);
    assertThat(result.shouldClose()).isTrue();
    verify(answerRepository).save(existingAnswer);
  }

  @Test
  @DisplayName("접속자 감소 후에도 미응답 접속자가 남아 있으면 열린 문항을 마감 대상으로 반환하지 않는다")
  void findFullyAnsweredQuestion_withUnansweredOnlineStudent_returnsEmpty() {
    var run = QuizRun.builder().id(77L).roomId(42L).status(QuizRunStatus.RUNNING).build();
    var question = RunQuestion.builder().id(812L).quizRun(run).status(RunQuestionStatus.OPEN).build();
    given(quizRunRepository.findTopByRoomIdOrderByIdDesc(42L)).willReturn(Optional.of(run));
    given(runQuestionRepository.findFirstByQuizRunIdAndStatus(77L, RunQuestionStatus.OPEN))
        .willReturn(Optional.of(question));
    given(answerRepository.countByRunQuestionIdAndParticipantIdIn(812L, Set.of(900L, 901L)))
        .willReturn(1L);

    assertThat(answerTxService.findFullyAnsweredQuestion(42L, Set.of(900L, 901L))).isEmpty();
  }

  @Test
  @DisplayName("접속자 감소 후 남은 접속자 전원이 답했으면 열린 문항을 마감 대상으로 반환한다")
  void findFullyAnsweredQuestion_allOnlineStudentsAnswered_returnsQuestion() {
    var run = QuizRun.builder().id(77L).roomId(42L).status(QuizRunStatus.RUNNING).build();
    var question = RunQuestion.builder().id(812L).quizRun(run).status(RunQuestionStatus.OPEN).build();
    given(quizRunRepository.findTopByRoomIdOrderByIdDesc(42L)).willReturn(Optional.of(run));
    given(runQuestionRepository.findFirstByQuizRunIdAndStatus(77L, RunQuestionStatus.OPEN))
        .willReturn(Optional.of(question));
    given(answerRepository.countByRunQuestionIdAndParticipantIdIn(812L, Set.of(900L, 901L)))
        .willReturn(2L);

    assertThat(answerTxService.findFullyAnsweredQuestion(42L, Set.of(900L, 901L))).contains(812L);
  }

  @Test
  @DisplayName("마감된 문항에 제출하면 QUESTION_CLOSED 예외를 던진다")
  void submitAnswer_questionClosed_throwsException() {
    Long roomId = 42L;
    Long participantId = 900L;
    Long runQuestionId = 812L;

    QuizRun quizRun = QuizRun.builder().id(77L).roomId(roomId).status(QuizRunStatus.RUNNING).build();
    RunQuestion question = RunQuestion.builder()
        .id(runQuestionId)
        .quizRun(quizRun)
        .status(RunQuestionStatus.CLOSED)
        .build();

    given(runQuestionRepository.findById(runQuestionId)).willReturn(Optional.of(question));

    assertThatThrownBy(() -> answerTxService.submitAnswer(
        roomId,
        participantId,
        new SubmitAnswerRequest(runQuestionId, 3001L),
        Set.of(participantId)
    ))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.QUESTION_CLOSED);
  }

  @Test
  @DisplayName("OPEN 문항의 마감 시각이 없으면 선택지 조회·답안 저장 전에 QUESTION_CLOSED로 거부한다")
  void submitAnswer_missingClosesAt_rejectsBeforeChoiceLookup() {
    var run = QuizRun.builder().id(77L).roomId(42L).status(QuizRunStatus.RUNNING).build();
    var question = RunQuestion.builder().id(812L).quizRun(run).status(RunQuestionStatus.OPEN).build();
    given(runQuestionRepository.findById(812L)).willReturn(Optional.of(question));

    assertThatThrownBy(() -> answerTxService.submitAnswer(42L, 900L,
        new SubmitAnswerRequest(812L, 3001L), Set.of(900L)))
        .isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CLOSED));

    verifyNoInteractions(runChoiceRepository, answerRepository);
  }

  @Test
  @DisplayName("문항이 아직 OPEN이어도 서버 시각이 closesAt + 1초를 넘으면 QUESTION_CLOSED로 거부한다 (#23)")
  void submitAnswer_afterClosesAtPlusOneSecond_throwsQuestionClosed() {
    Long roomId = 42L;
    Long runQuestionId = 812L;
    QuizRun quizRun = QuizRun.builder().id(77L).roomId(roomId).status(QuizRunStatus.RUNNING).build();
    // 마감 예약이 아직 실행되지 않아 상태는 OPEN이지만, 마감 시각은 2초 전에 지났다.
    RunQuestion question = RunQuestion.builder()
        .id(runQuestionId)
        .quizRun(quizRun)
        .status(RunQuestionStatus.OPEN)
        .closesAt(Instant.now(clock).minusSeconds(2))
        .build();
    given(runQuestionRepository.findById(runQuestionId)).willReturn(Optional.of(question));

    assertThatThrownBy(() -> answerTxService.submitAnswer(
        roomId,
        900L,
        new SubmitAnswerRequest(runQuestionId, 3001L),
        Set.of(900L)
    ))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.QUESTION_CLOSED);
  }
}
