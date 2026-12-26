package com.yeogidot.yeogidot.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.yeogidot.yeogidot.dto.PlaceDto;
import com.yeogidot.yeogidot.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * 카카오 키워드 장소 검색
 * 검색어 → 장소 이름, 주소, 좌표
 */
@Service
@RequiredArgsConstructor
public class PlaceSearchService {

    static final int MAX_QUERY_LENGTH = 100;
    private static final String KEYWORD_SEARCH_URL = "https://dapi.kakao.com/v2/local/search/keyword.json";

    @Value("${kakao.api.key}")
    private String kakaoApiKey;

    private final RestTemplate restTemplate;

    /** 정확도순으로 최대 15개(카카오 한 페이지)를 반환한다. 검색어가 비어 있으면 카카오를 호출하지 않는다. */
    public List<PlaceDto> search(String query) {
        String keyword = query.strip();
        if (keyword.isEmpty()) {
            return List.of();
        }
        if (keyword.length() > MAX_QUERY_LENGTH) {
            throw new BadRequestException("검색어는 " + MAX_QUERY_LENGTH + "자 이하로 입력해주세요.");
        }

        KeywordResponse response = request(keyword);
        if (response == null || response.documents() == null) {
            return List.of();
        }
        return response.documents().stream()
                .map(PlaceSearchService::toPlace)
                .filter(Objects::nonNull)
                .toList();
    }

    private KeywordResponse request(String keyword) {
        // 검색어의 &, +, % 같은 문자가 다른 뜻으로 읽히지 않도록 값으로 인코딩한다.
        URI uri = UriComponentsBuilder.fromUriString(KEYWORD_SEARCH_URL)
                .queryParam("query", "{query}")
                .encode()
                .buildAndExpand(keyword)
                .toUri();
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, "KakaoAK " + kakaoApiKey);

        try {
            return restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), KeywordResponse.class).getBody();
        } catch (RestClientException exception) {
            // 빈 목록으로 돌려주면 '검색 결과 없음'과 구분되지 않는다.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "카카오 장소 검색 실패", exception);
        }
    }

    private static PlaceDto toPlace(Document document) {
        if (document.x() == null || document.y() == null) {
            return null;
        }
        boolean hasRoadAddress = document.roadAddress() != null && !document.roadAddress().isBlank();
        return new PlaceDto(
                document.name(),
                hasRoadAddress ? document.roadAddress() : document.address(),
                document.y(),
                document.x()
        );
    }

    record KeywordResponse(List<Document> documents) {
    }

    /** 카카오는 x가 경도, y가 위도다. */
    record Document(
            @JsonProperty("place_name") String name,
            @JsonProperty("address_name") String address,
            @JsonProperty("road_address_name") String roadAddress,
            Double x,
            Double y
    ) {
    }
}
