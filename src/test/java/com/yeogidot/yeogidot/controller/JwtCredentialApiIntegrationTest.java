package com.yeogidot.yeogidot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogidot.yeogidot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.config.location=classpath:context-test.properties")
@AutoConfigureMockMvc
class JwtCredentialApiIntegrationTest {
    @MockitoBean S3Client s3Client;
    @MockitoBean RestTemplate restTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepareRedis() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(values);
        when(values.increment(anyString())).thenReturn(1L);
    }

    @Test
    void signupAndPasswordChangeBothAllowImmediateLoginAndRevokePreviousToken() throws Exception {
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String email = nonce + "@example.invalid";
        String firstPassword = "InitialPassword18";
        String nextPassword = "ChangedPassword29";

        mvc.perform(post("/api/auth/signup").contentType("application/json").content(json.writeValueAsString(Map.of(
                "email", email,
                "nickname", "jwt_" + nonce.substring(0, 12),
                "password", firstPassword,
                "password_check", firstPassword,
                "privacy_policy_agreed", true
        )))).andExpect(status().isCreated());

        String firstToken = login(email, firstPassword);
        mvc.perform(get("/api/auth/me").header("Authorization", firstToken)).andExpect(status().isOk());
        assertThat(users.findByEmail(email).orElseThrow().getAuthVersion()).isZero();

        mvc.perform(patch("/api/auth/password").header("Authorization", firstToken)
                .contentType("application/json").content(json.writeValueAsString(Map.of(
                        "password", firstPassword, "new_password", nextPassword
                )))).andExpect(status().isOk());

        String nextToken = login(email, nextPassword);
        mvc.perform(get("/api/auth/me").header("Authorization", nextToken)).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header("Authorization", firstToken)).andExpect(status().isUnauthorized());
        assertThat(users.findByEmail(email).orElseThrow().getAuthVersion()).isEqualTo(1);
    }

    private String login(String email, String password) throws Exception {
        var response = mvc.perform(post("/api/auth/login").contentType("application/json").content(
                json.writeValueAsString(Map.of("email", email, "password", password))
        )).andExpect(status().isOk()).andReturn().getResponse();
        return "Bearer " + json.readTree(response.getContentAsString()).get("access_token").asText();
    }
}
