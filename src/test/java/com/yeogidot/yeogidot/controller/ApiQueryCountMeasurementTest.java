package com.yeogidot.yeogidot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 조회 API의 HTTP 요청 1회당 SQL 실행 수를 측정한다.
 * 데이터 양이 다른 두 사용자로 같은 API를 호출해, 데이터가 늘 때 쿼리 수도 늘어나는 API(N+1 후보)를 찾는다.
 * 결과는 build/reports/query-count/api-query-count.md 에 기록한다. 운영 수치가 아니라 로컬 H2 기준 쿼리 수다.
 */
@SpringBootTest(properties = {
        "spring.config.location=classpath:context-test.properties",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@AutoConfigureMockMvc
class ApiQueryCountMeasurementTest {
    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;
    @Autowired EntityManagerFactory entityManagerFactory;

    /** 데이터 규모: 여행 수, 여행당 일차 수, 일차당 사진 수. 사진마다 댓글 1개, 일차마다 일기 1개. */
    private record Scale(String name, int travels, int days, int photosPerDay) {
        int photos() { return travels * days * photosPerDay; }
    }

    private record Fixture(String authorization, long travelId, String shareToken, long photoId) {}

    @Test
    void measureQueriesPerRequest() throws Exception {
        Scale small = new Scale("small", 1, 2, 1);
        Scale large = new Scale("large", 3, 4, 3);
        Fixture smallData = build(small);
        Fixture largeData = build(large);

        Map<String, int[]> rows = new LinkedHashMap<>();
        measure(rows, "GET /api/auth/me", smallData, largeData, f -> get("/api/auth/me").header("Authorization", f.authorization()));
        measure(rows, "GET /api/photos", smallData, largeData, f -> get("/api/photos").header("Authorization", f.authorization()));
        measure(rows, "GET /api/photos/{id}", smallData, largeData, f -> get("/api/photos/{id}", f.photoId()).header("Authorization", f.authorization()));
        measure(rows, "GET /api/photos/map-markers", smallData, largeData, f -> get("/api/photos/map-markers").header("Authorization", f.authorization()));
        measure(rows, "GET /api/travels", smallData, largeData, f -> get("/api/travels").header("Authorization", f.authorization()));
        measure(rows, "GET /api/travels/{id}", smallData, largeData, f -> get("/api/travels/{id}", f.travelId()).header("Authorization", f.authorization()));
        measure(rows, "GET /api/travels/{id}/days/1", smallData, largeData, f -> get("/api/travels/{id}/days/{n}", f.travelId(), 1).header("Authorization", f.authorization()));
        measure(rows, "GET /api/travels/{id}/share (기존 토큰)", smallData, largeData, f -> get("/api/travels/{id}/share", f.travelId()).header("Authorization", f.authorization()));
        measure(rows, "GET /api/travels/share/{token} (비로그인)", smallData, largeData, f -> get("/api/travels/share/{token}", f.shareToken()));

        String report = report(small, large, rows);
        System.out.println(report);
        Path out = Path.of("build", "reports", "query-count", "api-query-count.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report, StandardCharsets.UTF_8);
        assertThat(rows).hasSize(9);
    }

    private interface Request { RequestBuilder of(Fixture fixture); }

    private void measure(Map<String, int[]> rows, String name, Fixture small, Fixture large, Request request) throws Exception {
        rows.put(name, new int[]{count(request.of(small)), count(request.of(large))});
    }

    private int count(RequestBuilder request) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        mvc.perform(request).andExpect(status().isOk());
        return Math.toIntExact(statistics.getPrepareStatementCount());
    }

    private String report(Scale small, Scale large, Map<String, int[]> rows) {
        StringBuilder text = new StringBuilder()
                .append("# 조회 API 요청당 SQL 수 (로컬 H2)\n\n")
                .append(String.format("- small: 여행 %d · 일차 %d · 사진 %d%n", small.travels(), small.travels() * small.days(), small.photos()))
                .append(String.format("- large: 여행 %d · 일차 %d · 사진 %d%n", large.travels(), large.travels() * large.days(), large.photos()))
                .append("- 상세·일차·공유 API는 각 사용자의 첫 여행을 조회한다 (small 2일차·사진 2장, large 4일차·사진 12장).\n\n")
                .append("| API | small | large | 데이터에 따라 증가 |\n| --- | ---: | ---: | --- |\n");
        rows.forEach((name, counts) -> text.append(String.format("| %s | %d | %d | %s |%n",
                name, counts[0], counts[1], counts[1] > counts[0] ? "예" : "")));
        return text.toString();
    }

    private Fixture build(Scale scale) throws Exception {
        String email = UUID.randomUUID() + "@example.invalid";
        User saved = users.save(User.create(email, "test-only"));
        String authorization = "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());

        long firstTravel = -1;
        long firstPhoto = -1;
        for (int t = 0; t < scale.travels(); t++) {
            List<Map<String, Object>> metadata = new ArrayList<>();
            for (int d = 0; d < scale.days(); d++) {
                for (int p = 0; p < scale.photosPerDay(); p++) {
                    metadata.add(Map.of(
                            "originalName", "t" + t + "d" + d + "p" + p + ".png",
                            "takenAt", String.format("2026-0%d-%02dT1%d:00:00", t + 1, d + 1, p),
                            "latitude", 37.5 + p * 0.01,
                            "longitude", 127.0 + d * 0.01));
                }
            }
            JsonNode uploaded = upload(authorization, metadata);
            List<Long> photoIds = new ArrayList<>();
            uploaded.forEach(photo -> photoIds.add(photo.get("id").asLong()));
            long travelId = createTravel(authorization, photoIds);
            if (t == 0) {
                firstTravel = travelId;
                firstPhoto = photoIds.get(0);
            }
            for (long photoId : photoIds) {
                mvc.perform(post("/api/photos/{id}/comments", photoId).header("Authorization", authorization)
                                .contentType("application/json").content("{\"content\":\"comment\"}"))
                        .andExpect(status().is2xxSuccessful());
            }
            JsonNode detail = json.readTree(mvc.perform(get("/api/travels/{id}", travelId).header("Authorization", authorization))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
            for (JsonNode day : detail.get("days")) {
                mvc.perform(post("/api/travels/days/{dayId}/logs", day.get("dayId").asLong()).header("Authorization", authorization)
                                .contentType("application/json").content("{\"content\":\"diary\"}"))
                        .andExpect(status().isCreated());
            }
        }

        JsonNode share = json.readTree(mvc.perform(get("/api/travels/{id}/share", firstTravel).header("Authorization", authorization))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        String shareUrl = share.at("/data/shareUrl").asText();
        String shareToken = shareUrl.substring(shareUrl.lastIndexOf('/') + 1);
        return new Fixture(authorization, firstTravel, shareToken, firstPhoto);
    }

    private JsonNode upload(String authorization, List<Map<String, Object>> metadata) throws Exception {
        var request = multipart("/api/photos/upload");
        byte[] image;
        try (var out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out);
            image = out.toByteArray();
        }
        for (Map<String, Object> photo : metadata) {
            request.file(new MockMultipartFile("files", (String) photo.get("originalName"), "image/png", image));
        }
        var response = mvc.perform(request.param("metadata", json.writeValueAsString(metadata)).header("Authorization", authorization))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("uploadedPhotos");
    }

    private long createTravel(String authorization, List<Long> photoIds) throws Exception {
        var response = mvc.perform(post("/api/travels").header("Authorization", authorization).contentType("application/json")
                        .content(json.writeValueAsString(Map.of(
                                "title", "Query count",
                                "photoIds", photoIds,
                                "representativePhotoId", photoIds.get(0)))))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        return Long.parseLong(response.getContentAsString());
    }
}
