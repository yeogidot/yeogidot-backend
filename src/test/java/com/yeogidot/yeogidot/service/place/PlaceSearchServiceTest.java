package com.yeogidot.yeogidot.service.place;

import com.yeogidot.yeogidot.dto.PlaceDto;
import com.yeogidot.yeogidot.exception.BadRequestException;
import com.yeogidot.yeogidot.service.PlaceSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.net.SocketTimeoutException;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** 가짜 카카오 서버로 요청 형식과 응답 변환을 확인한다. 실제 카카오는 호출하지 않는다. */
class PlaceSearchServiceTest {
    private static final String URL = "https://dapi.kakao.com/v2/local/search/keyword.json?query=";

    private MockRestServiceServer kakao;
    private PlaceSearchService service;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        kakao = MockRestServiceServer.createServer(restTemplate);
        service = new PlaceSearchService(restTemplate);
        ReflectionTestUtils.setField(service, "kakaoApiKey", "test-key");
    }

    @Test
    void 카카오_응답을_이름_주소_좌표로_바꾼다() {
        kakao.expect(requestTo(URI.create(URL + "%EA%B4%91%EC%95%88%EB%A6%AC")))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "KakaoAK test-key"))
                .andRespond(withSuccess("""
                        {"meta": {"total_count": 2, "is_end": true},
                         "documents": [
                           {"id": "1", "place_name": "광안리해수욕장", "phone": "",
                            "address_name": "부산 수영구 광안동 192-20",
                            "road_address_name": "부산 수영구 광안해변로 219",
                            "x": "129.118666", "y": "35.153160"},
                           {"id": "2", "place_name": "광안대교", "phone": "",
                            "address_name": "부산 수영구 남천동",
                            "road_address_name": "",
                            "x": "129.128745", "y": "35.147593"}
                         ]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(service.search(" 광안리 ")).containsExactly(
                new PlaceDto("광안리해수욕장", "부산 수영구 광안해변로 219", 35.153160, 129.118666),
                new PlaceDto("광안대교", "부산 수영구 남천동", 35.147593, 129.128745));
        kakao.verify();
    }

    @Test
    void 특수문자도_검색어_그대로_보낸다() {
        kakao.expect(requestTo(URI.create(URL + "A%26B%2BC%20100%25")))
                .andRespond(withSuccess("{\"documents\": []}", MediaType.APPLICATION_JSON));

        assertThat(service.search("A&B+C 100%")).isEmpty();
        kakao.verify();
    }

    @Test
    void 빈_검색어는_카카오를_호출하지_않는다() {
        // 기대한 요청이 없으므로 호출하면 실패한다.
        assertThat(service.search("   ")).isEmpty();
        kakao.verify();
    }

    @Test
    void 검색어는_100자까지_받는다() {
        kakao.expect(requestTo(URI.create(URL + "a".repeat(100))))
                .andRespond(withSuccess("{\"documents\": []}", MediaType.APPLICATION_JSON));

        assertThat(service.search("a".repeat(100))).isEmpty();
        assertThatThrownBy(() -> service.search("a".repeat(101))).isInstanceOf(BadRequestException.class);
        kakao.verify();
    }

    @Test
    void 카카오_오류는_빈_결과로_숨기지_않고_503() {
        kakao.expect(requestTo(URI.create(URL + "a"))).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        kakao.expect(requestTo(URI.create(URL + "b"))).andRespond(withException(new SocketTimeoutException("timeout")));

        for (String query : new String[]{"a", "b"}) {
            assertThatThrownBy(() -> service.search(query))
                    .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                            assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        }
        kakao.verify();
    }
}
