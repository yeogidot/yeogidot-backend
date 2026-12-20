package com.yeogidot.yeogidot.service.r2;

import com.yeogidot.yeogidot.dto.PhotoUpdateRequest;
import com.yeogidot.yeogidot.dto.TravelUpdateRequest;
import com.yeogidot.yeogidot.entity.Photo;
import com.yeogidot.yeogidot.entity.Travel;
import com.yeogidot.yeogidot.entity.TravelDay;
import com.yeogidot.yeogidot.entity.User;
import com.yeogidot.yeogidot.repository.PhotoRepository;
import com.yeogidot.yeogidot.repository.TravelDayRepository;
import com.yeogidot.yeogidot.repository.TravelRepository;
import com.yeogidot.yeogidot.repository.UserRepository;
import com.yeogidot.yeogidot.service.PhotoService;
import com.yeogidot.yeogidot.service.TravelService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 대표사진이 비거나 다른 여행으로 옮겨지면 남은 사진 중 하나로 다시 정하는지 확인한다.
 * 고르는 규칙은 앱이 새 여행과 수정 화면에서 기본 대표사진을 정하는 규칙과 같다.
 * 촬영시각이 가장 이른 사진, 촬영시각이 있는 사진이 없으면 먼저 올린 사진이다.
 */
@SpringJUnitConfig(RepresentativePhotoFallbackIntegrationTest.Config.class)
@TestPropertySource(properties = "app.frontend.base-url=https://frontend.invalid")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RepresentativePhotoFallbackIntegrationTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 11, 26);
    private static final LocalDate DAY2 = DAY1.plusDays(1);

    @Autowired private TravelService travelService;
    @Autowired private PhotoService photoService;
    @Autowired private TravelRepository travels;
    @Autowired private TravelDayRepository days;
    @Autowired private PhotoRepository photos;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;

    private TransactionTemplate transaction;
    private User owner;

    @BeforeEach
    void setUp() {
        transaction = new TransactionTemplate(transactionManager);
        owner = users.save(User.create(UUID.randomUUID() + "@example.invalid", "test-password"));
    }

    @Test
    void 대표사진을_지우면_남은_사진_중_가장_먼저_찍은_사진이_대표사진이_된다() {
        Long travelId = travel(DAY1, DAY2);
        Long day1 = day(travelId, 1, DAY1);
        Long day2 = day(travelId, 2, DAY2);
        Long representative = photo(day1, at(DAY1, 9));
        photo(day1, at(DAY1, 15));
        Long earliestLeft = photo(day1, at(DAY1, 11)); // 늦게 올렸지만 먼저 찍은 사진
        photo(day2, at(DAY2, 8));
        setRepresentative(travelId, representative);

        photoService.deletePhoto(representative, owner.getId());

        assertThat(representativeOf(travelId)).isEqualTo(earliestLeft);
    }

    @Test
    void 첫날의_하나뿐인_사진이_대표사진이면_지운_뒤_다음_일차의_사진이_대표사진이_된다() {
        Long travelId = travel(DAY1, DAY2);
        Long day1 = day(travelId, 1, DAY1);
        Long day2 = day(travelId, 2, DAY2);
        Long representative = photo(day1, at(DAY1, 9));
        Long nextDayPhoto = photo(day2, at(DAY2, 9));
        setRepresentative(travelId, representative);

        photoService.deletePhoto(representative, owner.getId());

        assertThat(days.findById(day1)).isEmpty();
        assertThat(representativeOf(travelId)).isEqualTo(nextDayPhoto);
    }

    @Test
    void 직접_고른_대표사진은_다른_사진을_지워도_그대로다() {
        Long travelId = travel(DAY1, DAY1);
        Long day1 = day(travelId, 1, DAY1);
        Long earlier = photo(day1, at(DAY1, 9));
        Long chosen = photo(day1, at(DAY1, 18));
        setRepresentative(travelId, chosen);

        photoService.deletePhoto(earlier, owner.getId());

        assertThat(representativeOf(travelId)).isEqualTo(chosen);
    }

    @Test
    void 마지막_사진까지_지우면_대표사진은_비어_있다() {
        Long travelId = travel(DAY1, DAY1);
        Long day1 = day(travelId, 1, DAY1);
        Long only = photo(day1, at(DAY1, 9));
        setRepresentative(travelId, only);

        photoService.deletePhoto(only, owner.getId());

        assertThat(representativeOf(travelId)).isNull();
    }

    @Test
    void 대표사진이_비어_있던_여행은_다른_사진을_지울_때_채워진다() {
        Long travelId = travel(DAY1, DAY1);
        Long day1 = day(travelId, 1, DAY1);
        Long earliest = photo(day1, at(DAY1, 9));
        photo(day1, at(DAY1, 12));
        Long removed = photo(day1, at(DAY1, 15));

        photoService.deletePhoto(removed, owner.getId());

        assertThat(representativeOf(travelId)).isEqualTo(earliest);
    }

    @Test
    void 촬영시각이_있는_사진을_촬영시각이_없는_사진보다_먼저_고른다() {
        Long travelId = travel(DAY1, DAY2);
        Long day1 = day(travelId, 1, DAY1);
        Long day2 = day(travelId, 2, DAY2);
        Long representative = photo(day1, at(DAY1, 9));
        photo(day1, null); // 촬영시각이 없는 사진은 첫 일차에 들어간다.
        Long dated = photo(day2, at(DAY2, 10));
        setRepresentative(travelId, representative);

        photoService.deletePhoto(representative, owner.getId());

        assertThat(representativeOf(travelId)).isEqualTo(dated);
    }

    @Test
    void 촬영시각이_있는_사진이_없으면_먼저_올린_사진을_고른다() {
        Long travelId = travel(DAY1, DAY1);
        Long day1 = day(travelId, 1, DAY1);
        Long representative = photo(day1, at(DAY1, 9));
        Long firstUndated = photo(day1, null);
        photo(day1, null);
        setRepresentative(travelId, representative);

        photoService.deletePhoto(representative, owner.getId());

        assertThat(representativeOf(travelId)).isEqualTo(firstUndated);
    }

    @Test
    void 여행_수정에서_대표사진을_빼면_남은_사진_중_가장_먼저_찍은_사진이_대표사진이_된다() {
        Long travelId = travel(DAY1, DAY2);
        Long day1 = day(travelId, 1, DAY1);
        Long day2 = day(travelId, 2, DAY2);
        Long representative = photo(day1, at(DAY1, 9));
        Long kept = photo(day1, at(DAY1, 12));
        Long nextDay = photo(day2, at(DAY2, 8));
        setRepresentative(travelId, representative);

        TravelUpdateRequest request = new TravelUpdateRequest();
        request.setTitle("수정한 여행");
        request.setPhotoIds(List.of(nextDay, kept));
        travelService.updateTravel(travelId, request, owner);

        assertThat(representativeOf(travelId)).isEqualTo(kept);
    }

    @Test
    void 대표사진을_다른_여행의_일차로_옮기면_원래_여행은_남은_사진으로_다시_정한다() {
        MoveFixture fixture = seedMove();

        photoService.movePhotoToDay(fixture.moved(), fixture.targetDay(), owner.getId());

        assertThat(representativeOf(fixture.source())).isEqualTo(fixture.sourceLeft());
        assertThat(representativeOf(fixture.target())).isEqualTo(fixture.targetRepresentative());
    }

    @Test
    void 사진_수정으로_대표사진의_일차를_다른_여행으로_바꾸면_원래_여행은_남은_사진으로_다시_정한다() {
        MoveFixture fixture = seedMove();
        PhotoUpdateRequest request = new PhotoUpdateRequest();
        request.setDayId(fixture.targetDay());

        photoService.updatePhoto(fixture.moved(), request, owner);

        assertThat(representativeOf(fixture.source())).isEqualTo(fixture.sourceLeft());
        assertThat(representativeOf(fixture.target())).isEqualTo(fixture.targetRepresentative());
    }

    @Test
    void 다른_여행의_일차에_대표사진을_추가하면_원래_여행은_남은_사진으로_다시_정한다() {
        MoveFixture fixture = seedMove();

        travelService.addPhotosToDay(fixture.targetDay(), List.of(fixture.moved()), owner);

        assertThat(representativeOf(fixture.source())).isEqualTo(fixture.sourceLeft());
        assertThat(representativeOf(fixture.target())).isEqualTo(fixture.targetRepresentative());
    }

    /** 원래 여행에 대표사진과 남는 사진 한 장, 옮겨 갈 여행에 대표사진 한 장이 있다. */
    private MoveFixture seedMove() {
        Long source = travel(DAY1, DAY1);
        Long sourceDay = day(source, 1, DAY1);
        Long moved = photo(sourceDay, at(DAY1, 9));
        Long sourceLeft = photo(sourceDay, at(DAY1, 12));
        setRepresentative(source, moved);

        Long target = travel(DAY2, DAY2);
        Long targetDay = day(target, 1, DAY2);
        Long targetRepresentative = photo(targetDay, at(DAY2, 9));
        setRepresentative(target, targetRepresentative);
        return new MoveFixture(source, moved, sourceLeft, target, targetDay, targetRepresentative);
    }

    private record MoveFixture(Long source, Long moved, Long sourceLeft,
                               Long target, Long targetDay, Long targetRepresentative) { }

    private Long travel(LocalDate start, LocalDate end) {
        return transaction.execute(status -> travels.save(Travel.builder().user(owner).title("대표사진 여행")
                .startDate(start).endDate(end).build()).getId());
    }

    private Long day(Long travelId, int number, LocalDate date) {
        return transaction.execute(status -> days.save(TravelDay.builder()
                .travel(travels.findById(travelId).orElseThrow()).dayNumber(number).date(date).build()).getId());
    }

    private Long photo(Long dayId, LocalDateTime takenAt) {
        return transaction.execute(status -> photos.save(Photo.builder().user(owner)
                .travelDay(days.findById(dayId).orElseThrow()).takenAt(takenAt)
                .filePath("https://r2-test.invalid/" + UUID.randomUUID() + ".jpg").build()).getId());
    }

    private void setRepresentative(Long travelId, Long photoId) {
        transaction.executeWithoutResult(status ->
                travels.findById(travelId).orElseThrow().updateRepresentativePhoto(photoId));
    }

    private Long representativeOf(Long travelId) {
        return travels.findById(travelId).orElseThrow().getRepresentativePhotoId();
    }

    private static LocalDateTime at(LocalDate date, int hour) {
        return LocalDateTime.of(date, LocalTime.of(hour, 0));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import({R2DeletionTestConfiguration.class, TravelService.class})
    static class Config {
        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true)
                    .setType(EmbeddedDatabaseType.H2).build();
        }
    }
}
