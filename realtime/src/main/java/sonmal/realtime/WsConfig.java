package sonmal.realtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
class WsConfig implements WebSocketConfigurer {
    private final GatewayHandler handler;
    private final String[] origins;

    WsConfig(GatewayHandler handler, @Value("${sonmal.allowed-origins}") String[] origins) {
        this.handler = handler;
        this.origins = origins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws").setAllowedOrigins(origins);
    }

    // kp.frame 은 3KB 이상이라 Tomcat 기본 8KB 에 가깝다. 음성은 3200B 바이너리.
    @Bean
    ServletServerContainerFactoryBean wsContainer() {
        var c = new ServletServerContainerFactoryBean();
        c.setMaxTextMessageBufferSize(64 * 1024);
        c.setMaxBinaryMessageBufferSize(64 * 1024);
        return c;
    }
}
