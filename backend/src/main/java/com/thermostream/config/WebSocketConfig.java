package com.thermostream.config;

import com.thermostream.ws.StreamWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final StreamWebSocketHandler handler;
    private final AppProperties props;

    public WebSocketConfig(StreamWebSocketHandler handler, AppProperties props) {
        this.handler = handler;
        this.props = props;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/v1/stream")
                .addInterceptors(new HttpSessionHandshakeInterceptor())
                .setAllowedOrigins(props.getCors().getAllowedOrigins().toArray(new String[0]));
    }
}
