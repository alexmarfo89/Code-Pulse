package com.codepulse.config;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/** HTTP client wiring for outbound calls to the ML service. */
@Configuration
public class WebClientConfig {

    /**
     * Diffs are large, so the default 256 KiB in-memory buffer is raised.
     * Without this a big pull request fails with DataBufferLimitException
     * rather than returning a score.
     */
    private static final int MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024;

    /**
     * Connection pool for the ML service.
     *
     * <p>Sized above the expected concurrency so scoring calls queue inside
     * the pipeline's own timeout rather than blocking on connection
     * acquisition, which would surface as a confusing pool-exhaustion error
     * instead of a clean stage timeout.
     */
    @Bean
    public ConnectionProvider mlConnectionProvider() {
        return ConnectionProvider.builder("codepulse-ml")
                .maxConnections(128)
                .pendingAcquireMaxCount(512)
                .pendingAcquireTimeout(Duration.ofSeconds(2))
                .maxIdleTime(Duration.ofSeconds(30))
                .maxLifeTime(Duration.ofMinutes(10))
                .evictInBackground(Duration.ofSeconds(30))
                .build();
    }

    @Bean
    public WebClient mlWebClient(CodePulseProperties properties, ConnectionProvider mlConnectionProvider) {
        Duration timeout = properties.ml().timeout();

        HttpClient httpClient = HttpClient.create(mlConnectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)
                .responseTimeout(timeout)
                .compress(true)
                .doOnConnected(conn -> conn
                        .addHandlerLast(new ReadTimeoutHandler(timeout.toMillis(), TimeUnit.MILLISECONDS))
                        .addHandlerLast(new WriteTimeoutHandler(timeout.toMillis(), TimeUnit.MILLISECONDS)));

        return WebClient.builder()
                .baseUrl(properties.ml().baseUrl())
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_IN_MEMORY_BYTES))
                .build();
    }
}
