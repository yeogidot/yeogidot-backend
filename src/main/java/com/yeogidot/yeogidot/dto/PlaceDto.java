package com.yeogidot.yeogidot.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "장소 검색 결과")
public record PlaceDto(
        @Schema(description = "장소 이름", example = "광안리해수욕장") String name,
        @Schema(description = "주소. 도로명 주소가 없는 장소는 지번 주소", example = "부산 수영구 광안해변로 219") String address,
        @Schema(description = "위도", example = "35.1531") double latitude,
        @Schema(description = "경도", example = "129.1187") double longitude
) {
}
