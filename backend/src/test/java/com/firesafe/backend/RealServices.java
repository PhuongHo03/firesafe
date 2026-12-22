package com.firesafe.backend;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * MariaDB, Redis and RabbitMQ in the versions, and with the queue definitions, of docker-compose.yml.
 * They start once for the whole test run and are removed when it ends.
 */
abstract class RealServices {

    @ServiceConnection
    static final MariaDBContainer<?> mariadb = new MariaDBContainer<>("mariadb:11.4");

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    static final RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/definitions.json"), "/etc/rabbitmq/definitions.json")
            .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/rabbitmq.conf"), "/etc/rabbitmq/rabbitmq.conf")
            .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/enabled_plugins"), "/etc/rabbitmq/enabled_plugins");

    /** Stands in for the AI worker and for Prometheus. A request with no answer set here is cut off, as if the service were down. */
    static final Map<String, HttpHandler> answers = new ConcurrentHashMap<>();
    /** What the backend stored, by path: "/bucket/object". Stands in for MinIO, whose image left Docker Hub in 2026. */
    static final Map<String, byte[]> stored = new ConcurrentHashMap<>();
    static final HttpServer neighbours = serve(exchange -> {
        HttpHandler answer = answers.get(exchange.getRequestURI().getPath());
        if (answer != null) {
            answer.handle(exchange);
        }
    });
    static final HttpServer storage = serve(RealServices::objectStorage);

    static {
        Startables.deepStart(mariadb, redis, rabbit).join();
    }

    private static HttpServer serve(HttpHandler handler) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
            server.createContext("/", exchange -> {
                try (exchange) {
                    handler.handle(exchange);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void objectStorage(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] sent = exchange.getRequestBody().readAllBytes();
        boolean bucket = path.indexOf('/', 1) < 0;
        exchange.getResponseHeaders().add("ETag", "\"etag\"");
        exchange.getResponseHeaders().add("Last-Modified", "Tue, 22 Dec 2026 00:00:00 GMT");
        switch (exchange.getRequestMethod()) {
            case "PUT" -> {
                stored.put(path, sent);
                exchange.sendResponseHeaders(200, -1);
            }
            case "DELETE" -> {
                stored.remove(path);
                exchange.sendResponseHeaders(204, -1);
            }
            default -> {
                byte[] body = bucket ? "<LocationConstraint/>".getBytes(StandardCharsets.UTF_8) : stored.get(path);
                boolean send = body != null && exchange.getRequestMethod().equals("GET");
                exchange.sendResponseHeaders(body == null ? 404 : 200, send ? body.length : -1);
                if (send) {
                    exchange.getResponseBody().write(body);
                }
            }
        }
    }

    static HttpHandler json(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getAmqpPort);
        registry.add("minio.endpoint", () -> "http://127.0.0.1:" + storage.getAddress().getPort());
        registry.add("minio.access-key", () -> "minioadmin");
        registry.add("minio.secret-key", () -> "minioadmin");
        registry.add("firesafe.ai-worker.base-url", () -> "http://127.0.0.1:" + neighbours.getAddress().getPort());
        registry.add("firesafe.prometheus.base-url", () -> "http://127.0.0.1:" + neighbours.getAddress().getPort());
    }
}
