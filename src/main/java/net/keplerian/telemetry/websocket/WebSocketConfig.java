package net.keplerian.telemetry.websocket;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.lang.NonNull;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final KsdWebSocketHandler ksdWebSocketHandler;
    private final ProgramWebSocketHandler programWebSocketHandler;

    public WebSocketConfig(KsdWebSocketHandler ksdWebSocketHandler, ProgramWebSocketHandler programWebSocketHandler) {
        this.ksdWebSocketHandler = ksdWebSocketHandler;
        this.programWebSocketHandler = programWebSocketHandler;
    }

    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        // 軌道線（全天体分）を含む Telemetry は1MBを超えうる
        container.setMaxTextMessageBufferSize(16 * 1024 * 1024); // 16MB
        return container;
    }

    @Override
    public void registerWebSocketHandlers(@NonNull WebSocketHandlerRegistry registry) {
        if (ksdWebSocketHandler != null) {
            registry.addHandler(ksdWebSocketHandler, "/ksd")
                    .setAllowedOrigins("*");
        }
        // 自作の制御プログラム用。ブラウザ上のページからは localhost のものだけ（Origin を付けないプログラムはそのまま通る）
        registry.addHandler(programWebSocketHandler, "/ws/control")
                .setAllowedOriginPatterns("http://localhost:*", "http://127.0.0.1:*", "http://[::1]:*");
    }
}
