package com.sahmhoot.websocket;

import com.sahmhoot.websocket.presence.RoomPresenceInterceptor;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * STOMP 서버 설정(06 1절). 엔드포인트 /ws, 순수 WebSocket(SockJS 없음), 하트비트 10초, 순서 보장.
 *
 * <p>구독: /topic/rooms/{roomId}/..., /user/queue/... · 전송: /app/rooms/{roomId}/...
 *
 * <p>인바운드 인터셉터는 권한 검사 → 접속 추적(#65) 순서이고, receipt 헤더가 있는 구독에는 등록 뒤 RECEIPT를 보낸다(#64).
 *
 * <p>채널 실행기(#48): Spring Boot의 WebSocket 자동 구성(순서 0)은 {@code AsyncTaskExecutor} 빈이 하나뿐이면 그
 * 빈을 인바운드·아웃바운드 채널 실행기로 지정한다. 하트비트 스케줄러(스레드 1개)가 그 빈이 되어 서버 전체 STOMP 메시지가
 * 한 스레드에서 처리됐다. 이 설정을 자동 구성 뒤({@code @Order(1)})에 적용해 채널마다 전용 실행기를 지정한다.
 * 인바운드는 풀로 늘리고(세션 안 순서는 {@code preserveReceiveOrder}가 보장), 아웃바운드는 스레드 1개로 둔다.
 * 구독 RECEIPT처럼 브로커를 거치지 않고 아웃바운드로 바로 보내는 프레임이 있어, 여러 스레드로 보내면
 * 같은 세션에서 먼저 발행한 메시지보다 앞서 도착할 수 있다.
 */
@Configuration
@Order(1)
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

  /** 인바운드 풀 크기. 답 처리는 DB를 기다리므로 CPU 코어 수(운영 2개)보다 크게 둔다. 방 잠금 대기 중에는 DB 연결을 잡지 않는다. */
  static final int INBOUND_THREADS = 8;

  /** 아웃바운드는 보내는 순서를 지키려고 한 스레드로 처리한다. 전송은 세션 버퍼에 넣는 일이라 짧다. */
  static final int OUTBOUND_THREADS = 1;

  private final StompAuthChannelInterceptor authInterceptor;
  private final RoomPresenceInterceptor presenceInterceptor;
  private final SubscribeReceiptInterceptor subscribeReceiptInterceptor;

  @Value("${app.cors.allowed-origins:}")
  private List<String> allowedOrigins;

  @Override
  public void registerStompEndpoints(StompEndpointRegistry registry) {
    registry.addEndpoint("/ws").setAllowedOrigins(allowedOrigins.toArray(String[]::new));
    registry.setPreserveReceiveOrder(true);
  }

  @Override
  public void configureMessageBroker(MessageBrokerRegistry registry) {
    registry
        .enableSimpleBroker("/topic", "/queue")
        .setHeartbeatValue(new long[] {10_000, 10_000})
        .setTaskScheduler(stompHeartbeatScheduler());
    registry.setApplicationDestinationPrefixes("/app");
    registry.setUserDestinationPrefix("/user");
    registry.setPreservePublishOrder(true);
    // /user 구독은 브로커 채널에서 등록되므로 구독 RECEIPT 인터셉터를 여기에도 건다(#64).
    registry.configureBrokerChannel().interceptors(subscribeReceiptInterceptor);
  }

  @Override
  public void configureClientInboundChannel(ChannelRegistration registration) {
    // 순서 유지: 권한 검사에서 거부(null)된 프레임은 접속 추적까지 가지 않는다.
    // 구독 RECEIPT는 단순 브로커가 구독을 등록한 뒤(afterMessageHandled)에 보낸다.
    registration.interceptors(authInterceptor, presenceInterceptor, subscribeReceiptInterceptor);
    registration.executor(channelExecutor("ws-inbound-", INBOUND_THREADS));
  }

  @Override
  public void configureClientOutboundChannel(ChannelRegistration registration) {
    registration.executor(channelExecutor("ws-outbound-", OUTBOUND_THREADS));
  }

  /** 초기화·종료는 Spring이 한다. 프레임워크가 채널 실행기를 빈(clientInboundChannelExecutor 등)으로 등록한다. */
  private static ThreadPoolTaskExecutor channelExecutor(String threadNamePrefix, int threads) {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(threads);
    executor.setMaxPoolSize(threads);
    executor.setThreadNamePrefix(threadNamePrefix);
    return executor;
  }

  @Bean
  public ThreadPoolTaskScheduler stompHeartbeatScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("stomp-heartbeat-");
    scheduler.initialize();
    return scheduler;
  }
}
