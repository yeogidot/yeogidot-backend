package com.yeogidot.yeogidot.controller;

import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.support.TestImages;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 현재 업로드 구조의 기준선 실험: 동시 업로드가 DB 연결 풀을 얼마나 오래 점유하고,
 * 그동안 다른 조회 API가 어떤 영향을 받는지 측정한다.
 *
 * - 실제 Tomcat·Spring·Hikari(기본 최대 10개)·H2, 모의 R2(PutObject 마다 고정 지연)를 사용한다.
 * - 운영 수치가 아니다. R2 지연은 2026-10-17 운영 로그의 사진별 업로드 메서드 시간(0.9~2.2초)을 참고한 가정값이다.
 * - 실행: RUN_UPLOAD_EXPERIMENT=true ./gradlew test --tests "*UploadConnectionHoldExperimentTest"
 *   선택: UPLOAD_EXPERIMENT_R2_DELAY_MS(기본 1500), UPLOAD_EXPERIMENT_CONCURRENCY(기본 1,3,5,10,15)
 * 결과: build/reports/upload-experiment/connection-hold.md
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.location=classpath:context-test.properties",
        "spring.datasource.url=jdbc:h2:mem:upload-experiment;MODE=MySQL;DB_CLOSE_DELAY=-1"
})
@EnabledIfEnvironmentVariable(named = "RUN_UPLOAD_EXPERIMENT", matches = "(?i)true")
class UploadConnectionHoldExperimentTest {
    private static final int PHOTOS_PER_REQUEST = 5;
    private static final int PHOTO_BYTES = 200 * 1024;

    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;
    @Autowired DataSource dataSource;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private long r2DelayMs;

    @BeforeEach
    void slowR2() {
        r2DelayMs = Long.parseLong(System.getenv().getOrDefault("UPLOAD_EXPERIMENT_R2_DELAY_MS", "1500"));
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            Thread.sleep(r2DelayMs);
            return PutObjectResponse.builder().build();
        });
    }

    private record Sample(long millis, int status) {}

    private record Result(int uploads, List<Sample> uploadSamples, List<Sample> readSamples,
                          int maxActive, int maxPending, long wallMillis) {}

    @Test
    void measureConnectionHoldDuringConcurrentUploads() throws Exception {
        HikariPoolMXBean pool = ((HikariDataSource) dataSource).getHikariPoolMXBean();
        int poolSize = ((HikariDataSource) dataSource).getMaximumPoolSize();
        long connectionTimeout = ((HikariDataSource) dataSource).getConnectionTimeout();

        String reader = token();
        get("/api/travels", reader); // 워밍업

        List<Result> results = new ArrayList<>();
        for (String value : System.getenv().getOrDefault("UPLOAD_EXPERIMENT_CONCURRENCY", "1,3,5,10,15").split(",")) {
            results.add(run(Integer.parseInt(value.trim()), reader, pool));
        }

        String report = report(results, poolSize, connectionTimeout);
        System.out.println(report);
        Path out = Path.of("build", "reports", "upload-experiment", "connection-hold.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report, StandardCharsets.UTF_8);
        assertThat(results).isNotEmpty();
    }

    private Result run(int uploads, String reader, HikariPoolMXBean pool) throws Exception {
        List<String> uploaders = new ArrayList<>();
        for (int i = 0; i < uploads; i++) uploaders.add(token());

        ExecutorService executor = Executors.newFixedThreadPool(uploads + 2);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger maxPending = new AtomicInteger();
        List<Sample> reads = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch start = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                while (running.get()) {
                    maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                    maxPending.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                    sleep(20);
                }
            });
            executor.submit(() -> {
                await(start);
                while (running.get()) {
                    reads.add(get("/api/travels", reader));
                    sleep(100);
                }
            });
            List<Future<Sample>> futures = new ArrayList<>();
            for (String uploader : uploaders) {
                futures.add(executor.submit(() -> {
                    await(start);
                    return upload(uploader);
                }));
            }
            long begin = System.nanoTime();
            start.countDown();
            List<Sample> uploadSamples = new ArrayList<>();
            for (Future<Sample> future : futures) uploadSamples.add(future.get());
            long wall = (System.nanoTime() - begin) / 1_000_000;
            sleep(500);
            running.set(false);
            return new Result(uploads, uploadSamples, new ArrayList<>(reads), maxActive.get(), maxPending.get(), wall);
        } finally {
            running.set(false);
            executor.shutdownNow();
        }
    }

    private String token() {
        User saved = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-only"));
        return "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());
    }

    private Sample get(String path, String authorization) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", authorization).timeout(Duration.ofSeconds(90)).GET().build();
        return send(request);
    }

    private Sample upload(String authorization) {
        String boundary = "----experiment" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        StringBuilder metadata = new StringBuilder("[");
        byte[] photo = TestImages.webp(PHOTO_BYTES);
        new Random(42).nextBytes(photo);
        for (int i = 0; i < PHOTOS_PER_REQUEST; i++) {
            String name = "p" + i + ".webp";
            metadata.append(i == 0 ? "" : ",").append("{\"originalName\":\"").append(name)
                    .append("\",\"takenAt\":\"2026-04-0").append(i + 1).append("T10:00:00\"}");
            write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"; filename=\"" + name
                    + "\"\r\nContent-Type: image/webp\r\n\r\n");
            body.writeBytes(photo);
            write(body, "\r\n");
        }
        metadata.append("]");
        write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"metadata\"\r\n\r\n" + metadata + "\r\n--" + boundary + "--\r\n");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/photos/upload"))
                .header("Authorization", authorization)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(180))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return send(request);
    }

    private Sample send(HttpRequest request) {
        long begin = System.nanoTime();
        int status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception exception) {
            status = -1;
        }
        return new Sample((System.nanoTime() - begin) / 1_000_000, status);
    }

    private String report(List<Result> results, int poolSize, long connectionTimeout) {
        StringBuilder text = new StringBuilder()
                .append("# 동시 업로드 중 DB 연결 점유 실험 (로컬, 모의 R2)\n\n")
                .append(String.format("- 조건: 요청당 사진 %d장(WebP, 각 %dKB), 모의 R2 PutObject 지연 %dms, Hikari 최대 %d개, 연결 대기 한도 %dms%n",
                        PHOTOS_PER_REQUEST, PHOTO_BYTES / 1024, r2DelayMs, poolSize, connectionTimeout))
                .append("- 조회 API: 업로드와 별개 사용자가 `GET /api/travels`를 100ms 간격으로 순차 호출\n")
                .append("- H2 메모리 DB와 모의 R2를 사용한 로컬 실험이며 운영 수치가 아니다.\n\n")
                .append("| 동시 업로드 요청 | 업로드 완료 시간 (중앙값 / 최대, ms) | 업로드 실패 | 연결 사용 최대 | 연결 대기 스레드 최대 | 조회 API (중앙값 / p95 / 최대, ms) | 조회 실패 / 호출 |\n")
                .append("| ---: | --- | ---: | ---: | ---: | --- | --- |\n");
        for (Result r : results) {
            List<Long> up = r.uploadSamples().stream().map(Sample::millis).sorted().toList();
            List<Long> rd = r.readSamples().stream().map(Sample::millis).sorted().toList();
            long upFail = r.uploadSamples().stream().filter(s -> s.status() != 201).count();
            long rdFail = r.readSamples().stream().filter(s -> s.status() != 200).count();
            text.append(String.format("| %d | %d / %d | %d | %d | %d | %s | %d / %d |%n",
                    r.uploads(), pct(up, 50), pct(up, 100), upFail, r.maxActive(), r.maxPending(),
                    rd.isEmpty() ? "-" : pct(rd, 50) + " / " + pct(rd, 95) + " / " + pct(rd, 100),
                    rdFail, rd.size()));
        }
        return text.toString();
    }

    private static long pct(List<Long> sorted, int percentile) {
        if (sorted.isEmpty()) return -1;
        int index = (int) Math.ceil(percentile / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static void write(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
