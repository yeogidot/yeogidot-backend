package com.yeogidot.yeogidot.controller;

import com.yeogidot.yeogidot.dto.PlaceDto;
import com.yeogidot.yeogidot.service.PlaceSearchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "장소", description = "장소 검색 API")
@RestController
@RequestMapping("/api/places")
@RequiredArgsConstructor
public class PlaceController {

    private final PlaceSearchService placeSearchService;

    @Operation(
            summary = "장소 검색",
            description = "검색어로 국내 장소를 찾아 정확도순으로 최대 15개를 반환합니다. 결과가 없거나 검색어가 비어 있으면 빈 배열입니다. "
                    + "고른 장소의 latitude, longitude를 PATCH /api/photos/{photoId}로 보내면 사진 위치가 바뀝니다."
    )
    @ApiResponse(responseCode = "200", description = "검색 성공")
    @ApiResponse(responseCode = "400", description = "query가 없거나 100자를 넘음")
    @ApiResponse(responseCode = "401", description = "인증 실패")
    @ApiResponse(responseCode = "503", description = "카카오 장소 검색을 이용할 수 없음")
    @GetMapping("/search")
    public List<PlaceDto> search(
            @Parameter(description = "검색어 (100자 이하)", example = "광안리해수욕장", required = true)
            @RequestParam String query
    ) {
        return placeSearchService.search(query);
    }
}
