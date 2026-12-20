package com.yeogidot.yeogidot.service;

import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import org.springframework.data.domain.PageRequest;

/**
 * 대표사진이 비면 남은 사진 중 하나로 다시 정한다.
 * 앱이 새 여행과 수정 화면에서 기본 대표사진을 정하는 규칙과 같다.
 * 촬영시각이 가장 이른 사진, 촬영시각이 있는 사진이 없으면 먼저 올린 사진이다.
 * 사용자가 고른 대표사진은 바꾸지 않는다.
 */
final class RepresentativePhotos {

    private RepresentativePhotos() {
    }

    static void fillIfMissing(Travel travel, PhotoRepository photos) {
        if (travel == null || travel.getRepresentativePhotoId() != null) {
            return;
        }
        photos.findRepresentativeCandidateIds(travel.getId(), PageRequest.of(0, 1)).stream()
                .findFirst()
                .ifPresent(travel::updateRepresentativePhoto);
    }

    /** 대표사진이 다른 여행으로 옮겨졌으면 원래 여행의 대표사진을 다시 정한다. */
    static void afterMove(Long photoId, Travel source, Travel target, PhotoRepository photos) {
        boolean movedOut = source != null && (target == null || !source.getId().equals(target.getId()));
        if (movedOut && photoId.equals(source.getRepresentativePhotoId())) {
            source.updateRepresentativePhoto(null);
        }
        fillIfMissing(source, photos);
        fillIfMissing(target, photos);
    }
}
