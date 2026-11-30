package com.yeogidot.yeogidot.service.travel;

import com.yeogidot.yeogidot.service.GeoCodingService;
import com.yeogidot.yeogidot.service.R2DeletionTaskService;
import com.yeogidot.yeogidot.service.TravelService;
import com.yeogidot.yeogidot.dto.TravelUpdateRequest;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.entity.TravelDay;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.TravelLogRepository;
import com.yeogidot.yeogidot.repository.TravelRepository;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.security.OwnershipValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TravelUpdateConsistencyTest {

    private static final Long USER_ID = 1L;
    private static final Long TRAVEL_ID = 100L;
    private static final String REMOVED_PHOTO_URL = "https://cdn.example.com/removed.jpg";

    @Mock
    private TravelRepository travelRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private PhotoRepository photoRepository;
    @Mock
    private TravelDayRepository travelDayRepository;
    @Mock
    private TravelLogRepository travelLogRepository;
    @Mock
    private R2DeletionTaskService r2DeletionTasks;
    @Mock
    private GeoCodingService geoCodingService;

    private TravelService travelService;
    private User owner;
    private Travel travel;
    private TravelDay day;

    @BeforeEach
    void setUp() {
        travelService = new TravelService(
                travelRepository,
                userRepository,
                photoRepository,
                travelDayRepository,
                travelLogRepository,
                geoCodingService,
                new OwnershipValidator(),
                r2DeletionTasks
        );

        owner = User.builder()
                .id(USER_ID)
                .email("owner@example.com")
                .password("encoded-password")
                .build();

        travel = Travel.builder()
                .id(TRAVEL_ID)
                .user(owner)
                .title("기존 여행")
                .startDate(LocalDate.of(2026, 7, 29))
                .endDate(LocalDate.of(2026, 7, 29))
                .representativePhotoId(1L)
                .build();

        day = TravelDay.builder()
                .id(10L)
                .travel(travel)
                .dayNumber(1)
                .date(LocalDate.of(2026, 7, 29))
                .build();

        when(travelRepository.findById(TRAVEL_ID)).thenReturn(Optional.of(travel));
        when(travelDayRepository.findByTravelId(TRAVEL_ID)).thenReturn(List.of(day));
    }

    @Test
    void 모든_검증이_끝나기_전에는_R2_파일을_삭제하지_않는다() {
        Photo removedPhoto = photo(1L, REMOVED_PHOTO_URL, day);
        when(photoRepository.findByTravelDayIn(anyList())).thenReturn(List.of(removedPhoto));
        when(photoRepository.findById(999L)).thenReturn(Optional.empty());

        TravelUpdateRequest request = updateRequest(List.of(999L), null);

        assertThrows(
                IllegalArgumentException.class,
                () -> travelService.updateTravel(TRAVEL_ID, request, owner)
        );

        verifyNoInteractions(r2DeletionTasks);
        verify(photoRepository, never()).delete(removedPhoto);
    }

    @Test
    void 새로_추가하는_사진도_최종_목록에_있으면_대표_사진으로_설정할_수_있다() {
        Photo keptPhoto = photo(1L, "https://cdn.example.com/kept.jpg", day);
        Photo addedPhoto = photo(2L, "https://cdn.example.com/added.jpg", null);

        when(photoRepository.findByTravelDayIn(anyList())).thenReturn(List.of(keptPhoto));
        when(photoRepository.findById(2L)).thenReturn(Optional.of(addedPhoto));

        TravelUpdateRequest request = updateRequest(List.of(1L, 2L), 2L);

        assertDoesNotThrow(() -> travelService.updateTravel(TRAVEL_ID, request, owner));

        assertEquals(2L, travel.getRepresentativePhotoId());
        assertEquals(day, addedPhoto.getTravelDay());
        verifyNoInteractions(r2DeletionTasks);
    }

    @Test
    void updatesTitleWithoutQueuingPhotoDeletionWhenPhotoIdsAreOmitted() {
        TravelUpdateRequest request = updateRequest(null, null);
        request.setTitle("수정된 여행");

        travelService.updateTravel(TRAVEL_ID, request, owner);

        assertEquals("수정된 여행", travel.getTitle());
        verifyNoInteractions(photoRepository, r2DeletionTasks);
    }

    private Photo photo(Long id, String url, TravelDay travelDay) {
        return Photo.builder()
                .id(id)
                .user(owner)
                .travelDay(travelDay)
                .filePath(url)
                .originalName(id + ".jpg")
                .takenAt(LocalDateTime.of(2026, 7, 29, 12, 0))
                .build();
    }

    private TravelUpdateRequest updateRequest(List<Long> photoIds, Long representativePhotoId) {
        TravelUpdateRequest request = new TravelUpdateRequest();
        request.setPhotoIds(photoIds);
        request.setRepresentativePhotoId(representativePhotoId);
        return request;
    }
}
