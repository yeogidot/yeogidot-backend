package com.yeogidot.yeogidot.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 사진 정보 수정 요청 DTO (PATCH)
 * - null이 아닌 필드만 수정됨
 */
@Data
@Schema(description = "사진 정보 수정 요청")
public class PhotoUpdateRequest {
    
    @Schema(description = "촬영 시간 (ISO 8601 형식). 촬영 날짜에 맞춰 여행 일차가 자동 변경됩니다. dayId도 함께 보내면 해당 일차로 이동한 뒤 촬영 날짜에 맞춰 정리합니다.", example = "2025-01-15T14:30:00", nullable = true)
    private LocalDateTime takenAt;
    
    @Schema(description = "직접 이동할 여행 일차의 DB ID (일차 번호가 아님). takenAt도 함께 보내면 이 일차로 이동한 뒤 촬영 날짜에 맞춰 정리합니다.", example = "5", nullable = true)
    private Long dayId;
    
    @Schema(description = "위도", example = "37.5665", nullable = true)
    @DecimalMin(value = "-90", message = "위도는 -90에서 90 사이여야 합니다.")
    @DecimalMax(value = "90", message = "위도는 -90에서 90 사이여야 합니다.")
    private Double latitude;
    
    @Schema(description = "경도", example = "126.9780", nullable = true)
    @DecimalMin(value = "-180", message = "경도는 -180에서 180 사이여야 합니다.")
    @DecimalMax(value = "180", message = "경도는 -180에서 180 사이여야 합니다.")
    private Double longitude;
}
