package com.yeogidot.yeogidot.controller;

import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 앱이 보내는 요청 그대로, 인증부터 응답 형식까지 확인한다. 카카오만 가짜 서버로 바꾼다. */
@SpringBootTest(properties = "spring.config.location=classpath:context-test.properties")
@AutoConfigureMockMvc
class PlaceSearchIntegrationTest {
    @MockitoBean S3Client s3Client;
    @MockitoBean StringRedisTemplate redisTemplate;

    @Autowired RestTemplate restTemplate;
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider tokens;
    private MockRestServiceServer kakao;
    private String authorization;

    @BeforeEach
    void setUp() {
        kakao = MockRestServiceServer.createServer(restTemplate);
        User saved = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-only"));
        authorization = "Bearer " + tokens.createToken(users.findById(saved.getId()).orElseThrow());
    }

    @Test
    void 로그인한_사용자에게_장소_배열을_준다() throws Exception {
        kakao.expect(method(HttpMethod.GET)).andRespond(withSuccess("""
                {"documents": [{"place_name": "광안리해수욕장", "address_name": "부산 수영구 광안동 192-20",
                  "road_address_name": "부산 수영구 광안해변로 219", "x": "129.118666", "y": "35.153160"}]}
                """, MediaType.APPLICATION_JSON));

        mvc.perform(get("/api/places/search").param("query", "광안리").header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("광안리해수욕장"))
                .andExpect(jsonPath("$[0].address").value("부산 수영구 광안해변로 219"))
                .andExpect(jsonPath("$[0].latitude").value(35.15316))
                .andExpect(jsonPath("$[0].longitude").value(129.118666));
    }

    @Test
    void 로그인하지_않으면_401() throws Exception {
        mvc.perform(get("/api/places/search").param("query", "광안리"))
                .andExpect(status().isUnauthorized());
        kakao.verify();
    }

    @Test
    void 검색어가_없거나_너무_길면_400() throws Exception {
        mvc.perform(get("/api/places/search").header("Authorization", authorization))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/places/search").param("query", "a".repeat(101)).header("Authorization", authorization))
                .andExpect(status().isBadRequest());
        kakao.verify();
    }

    @Test
    void 카카오가_실패하면_503이고_내부_정보는_숨긴다() throws Exception {
        kakao.expect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("{\"message\":\"wrong appKey\"}"));

        mvc.perform(get("/api/places/search").param("query", "광안리").header("Authorization", authorization))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(content().string(not(containsString("appKey"))));
    }
}
