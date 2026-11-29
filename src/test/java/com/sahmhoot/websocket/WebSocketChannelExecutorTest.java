package com.sahmhoot.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.ExecutorSubscribableChannel;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.ActiveProfiles;

/**
 * STOMP 채널 실행기(#48). 하트비트 스케줄러(스레드 1개)가 채널 실행기로 쓰이면 서버 전체 STOMP 메시지가 한 스레드에서
 * 처리된다. Spring Boot 자동 구성이 지정한 실행기를 WebSocketConfig가 덮어쓰는지 확인한다.
 * 아웃바운드도 스레드 1개지만 하트비트 스케줄러와 다른 전용 실행기다.
 */
@SpringBootTest
@ActiveProfiles("test")
class WebSocketChannelExecutorTest {

  @Autowired @Qualifier("clientInboundChannel") ExecutorSubscribableChannel inbound;
  @Autowired @Qualifier("clientOutboundChannel") ExecutorSubscribableChannel outbound;
  @Autowired SimpleBrokerMessageHandler broker;

  @Test
  void 인바운드는_풀_아웃바운드는_전용_단일_스레드를_쓴다() {
    assertPool(inbound.getExecutor(), "ws-inbound-", WebSocketConfig.INBOUND_THREADS);
    // RECEIPT 같은 직접 전송 프레임이 브로커 메시지를 앞지르지 않도록 한 스레드로 보낸다.
    assertPool(outbound.getExecutor(), "ws-outbound-", 1);
    assertThat(inbound.getExecutor()).isNotSameAs(outbound.getExecutor());
  }

  @Test
  void 하트비트_스케줄러는_브로커만_쓴다() {
    assertThat(broker.getTaskScheduler()).isNotNull();
    assertThat(broker.getTaskScheduler()).isNotSameAs(inbound.getExecutor());
    assertThat(broker.getTaskScheduler()).isNotSameAs(outbound.getExecutor());
  }

  @Test
  void 인바운드_작업_여러_개가_동시에_실행된다() throws InterruptedException {
    Executor executor = inbound.getExecutor();
    int tasks = WebSocketConfig.INBOUND_THREADS;
    CountDownLatch started = new CountDownLatch(tasks);
    CountDownLatch release = new CountDownLatch(1);
    for (int i = 0; i < tasks; i++) {
      executor.execute(() -> {
        started.countDown();
        try {
          // 판정이 끝날 때까지 스레드를 붙잡아 둔다. 시간이 다 돼 먼저 풀리면 다른 작업이 그 스레드를 이어받아 판정이 틀린다.
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
    }
    try {
      // 스레드가 부족하면 앞 작업이 release를 기다리는 동안 나머지가 시작하지 못한다.
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
    }
  }

  private static void assertPool(Executor executor, String threadNamePrefix, int threads) {
    assertThat(executor).isInstanceOf(ThreadPoolTaskExecutor.class);
    ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) executor;
    assertThat(pool.getCorePoolSize()).isEqualTo(threads);
    assertThat(pool.getMaxPoolSize()).isEqualTo(threads);
    assertThat(pool.getThreadNamePrefix()).isEqualTo(threadNamePrefix);
  }
}
