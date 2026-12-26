package com.yeogidot.yeogidot.service;

import com.yeogidot.yeogidot.dto.TravelDto;
import com.yeogidot.yeogidot.entity.*;
import com.yeogidot.yeogidot.exception.BadRequestException;
import com.yeogidot.yeogidot.exception.ResourceNotFoundException;
import com.yeogidot.yeogidot.repository.*;
import com.yeogidot.yeogidot.security.OwnershipValidator;
import com.yeogidot.yeogidot.observability.UploadTiming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

// 여행 서비스
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TravelService {

    private final TravelRepository travelRepository;
    private final UserRepository userRepository;
    private final PhotoRepository photoRepository;
    private final TravelDayRepository travelDayRepository;
    private final TravelLogRepository travelLogRepository;
    private final GeoCodingService geoCodingService;
    private final OwnershipValidator ownershipValidator;
    private final R2DeletionTaskService r2DeletionTasks;

    @Value("${app.frontend.base-url}")
    private String frontendBaseUrl;


    // === 여행 목록 조회 ===
    public List<TravelDto.Info> getMyTravels(User user) {
        List<Travel> travels = travelRepository.findAllByUserOrderByIdDesc(user);

        // N+1 개선: 대표 사진 ID 목록을 모아 IN절로 한 번에 조회
        List<Long> representativePhotoIds = travels.stream()
                .map(Travel::getRepresentativePhotoId)
                .filter(id -> id != null)
                .collect(Collectors.toList());

        Map<Long, String> photoUrlMap = photoRepository.findAllById(representativePhotoIds)
                .stream()
                .collect(Collectors.toMap(Photo::getId, Photo::getFilePath));

        return travels.stream().map(travel -> {
            String photoUrl = travel.getRepresentativePhotoId() != null
                    ? photoUrlMap.get(travel.getRepresentativePhotoId())
                    : null;

            return TravelDto.Info.builder()
                    .travelId(travel.getId())
                    .title(travel.getTitle())
                    .trvRegion(travel.getTrvRegion())
                    .startDate(travel.getStartDate())
                    .endDate(travel.getEndDate())
                    .representativeImageUrl(photoUrl)
                    .build();
        }).collect(Collectors.toList());
    }

    // === 여행 생성 ===
    @Transactional
    public Long createTravel(TravelDto.CreateRequest request, User user) {
        userRepository.lockForTravelMutation(user.getId());
        UploadTiming.watchTransaction(System.nanoTime());
        try (var timing = UploadTiming.start("travel_create_service")) {
            Long id = doCreateTravel(request, user);
            timing.success();
            return id;
        }
    }

    private Long doCreateTravel(TravelDto.CreateRequest request, User user) {
        // 1단계: 사진 유효성 검증
        if (request.getPhotoIds() == null || request.getPhotoIds().isEmpty()) {
            throw new IllegalArgumentException("최소 1장 이상의 사진을 선택해주세요.");
        }

        // 2단계: 요청 사진 조회 및 소유권 검증
        // 중복 ID는 기존 요청 동작에 영향을 주지 않도록 제거한 뒤 한 번에 조회한다.
        Set<Long> requestedPhotoIds = new LinkedHashSet<>(request.getPhotoIds());
        List<Photo> requestedPhotos = photoRepository.findAllById(requestedPhotoIds);

        if (requestedPhotos.size() != requestedPhotoIds.size()) {
            throw new ResourceNotFoundException("사용할 수 없는 사진이 포함되어 있습니다.");
        }

        ownershipValidator.validatePhotoOwners(requestedPhotos, user.getId());

        Long representativePhotoId = request.getRepresentativePhotoId();
        if (representativePhotoId == null || !requestedPhotoIds.contains(representativePhotoId)) {
            throw new BadRequestException("대표 사진을 올바르게 선택해주세요.");
        }

        boolean hasExplicitPeriod = request.getStartDate() != null && request.getEndDate() != null;
        NavigableMap<LocalDate, List<Photo>> photosByDate = groupPhotosByDate(
                requestedPhotos, hasExplicitPeriod ? request.getStartDate() : null);

        // 4단계: 여행 기간 결정
        LocalDate startDate;
        LocalDate endDate;

        if (hasExplicitPeriod) {
            // 사용자가 직접 입력한 날짜 사용
            startDate = request.getStartDate();
            endDate = request.getEndDate();
        } else {
            // 사진 날짜 기반 자동 생성
            startDate = photosByDate.firstKey();
            endDate = photosByDate.lastKey();
        }

        // 5단계: 지역명 자동 결정 (위도/경도 기반)
        String trvRegion = request.getTrvRegion();
        if (trvRegion == null || trvRegion.isEmpty()) {
            // 가장 많이 등장하는 지역명 찾기
            Map<String, Long> regionCount = requestedPhotos.stream()
                    .filter(photo -> photo.getLatitude() != null && photo.getLongitude() != null)
                    .map(photo -> geoCodingService.getRegionFromCoordinates(
                            photo.getLatitude(),
                            photo.getLongitude()
                    ))
                    .filter(region -> region != null)
                    .collect(Collectors.groupingBy(
                            region -> region,
                            Collectors.counting()
                    ));

            trvRegion = regionCount.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse("미지정");

            log.info("🗺️ 자동 지역 설정: {}", trvRegion);
        }

        // 6단계: 여행 기록 생성
        Travel travel = Travel.builder()
                .title(request.getTitle())
                .trvRegion(trvRegion) // 자동 설정된 지역명
                .startDate(startDate)
                .endDate(endDate)
                .representativePhotoId(request.getRepresentativePhotoId())
                .user(user)
                .build();

        travelRepository.save(travel);

        // 7단계: 사진을 일차에 연결하고 지역을 설정한다.
        int dayNumber = 1;

        for (var entry : photosByDate.entrySet()) {
            TravelDay day = TravelDay.builder()
                    .travel(travel)
                    .dayNumber(dayNumber++)
                    .date(entry.getKey())
                    .build();
            travelDayRepository.save(day);
            for (Photo photo : entry.getValue()) {
                photo.setTravelDay(day);
                photoRepository.save(photo);
            }
            updateDayRegionFromPhotos(day, entry.getValue());
        }

        return travel.getId();
    }

    private NavigableMap<LocalDate, List<Photo>> groupPhotosByDate(List<Photo> photos, LocalDate explicitStartDate) {
        NavigableMap<LocalDate, List<Photo>> photosByDate = new TreeMap<>();
        List<Photo> undatedPhotos = new ArrayList<>();
        for (Photo photo : photos) {
            if (photo.getTakenAt() == null) {
                undatedPhotos.add(photo);
            } else {
                LocalDate captureDate = photo.getTakenAt().toLocalDate();
                photosByDate.computeIfAbsent(captureDate, date -> new ArrayList<>()).add(photo);
            }
        }
        if (undatedPhotos.isEmpty()) {
            return photosByDate;
        }

        // 일차에만 대체 날짜를 사용하고 사진의 촬영 일시는 비워 둔다.
        LocalDate groupDate = photosByDate.isEmpty() ? explicitStartDate : photosByDate.firstKey();
        if (groupDate == null) {
            groupDate = undatedPhotos.stream()
                    .map(Photo::getCreatedDate)
                    .filter(Objects::nonNull)
                    .map(LocalDateTime::toLocalDate)
                    .min(LocalDate::compareTo)
                    .orElseGet(LocalDate::now);
        }
        photosByDate.computeIfAbsent(groupDate, date -> new ArrayList<>()).addAll(undatedPhotos);
        return photosByDate;
    }

    // === 여행 상세 조회 (N+1 해결 + 조회 시 데이터 수정 제거) ===
    public TravelDto.DetailResponse getTravelDetail(Long travelId, User user) {
        // 1단계: Travel + TravelDays 조회
        Travel travel = travelRepository.findByIdWithDetails(travelId)
                .orElseThrow(() -> new ResourceNotFoundException("여행 기록", travelId));

        // 권한 검증
        ownershipValidator.validateTravelOwner(
                travel,
                user.getId(),
                "해당 여행을 조회할 권한이 없습니다."
        );

        // 2단계: TravelDays + Photos 조회 (별도 쿼리, 영속성 컨텍스트에 로드)
        travelRepository.findDaysWithPhotos(travelId);

        // 3단계: Photos + Comments 조회 (별도 쿼리, 영속성 컨텍스트에 로드)
        travelRepository.findPhotosWithComments(travelId);

        // 4단계: TravelLogs 조회 (별도 쿼리, 영속성 컨텍스트에 로드)
        travelRepository.findDaysWithLogs(travelId);

        // 날짜순으로 정렬 (DB 수정 없이 메모리에서만 정렬)
        List<TravelDto.TravelDayDetail> sortedDays = travel.getTravelDays().stream()
                .sorted((d1, d2) -> d1.getDate().compareTo(d2.getDate()))
                .map(this::mapToDayDetail)
                .collect(Collectors.toList());

        return TravelDto.DetailResponse.builder()
                .travelId(travel.getId())
                .title(travel.getTitle())
                .trvRegion(travel.getTrvRegion())
                .representativePhotoId(travel.getRepresentativePhotoId())
                .shareUrl(shareUrlOf(travel))
                .startDate(travel.getStartDate())
                .endDate(travel.getEndDate())
                .days(sortedDays)
                .build();
    }

    // === 여행 삭제 ===
    @Transactional
    public void deleteTravel(Long travelId, User user) {
        userRepository.lockForTravelMutation(user.getId());
        Travel travel = travelRepository.findById(travelId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 여행입니다."));

        // 권한 검증
        ownershipValidator.validateTravelOwner(travel, user.getId(), "삭제 권한이 없습니다.");

        // 일차별 사진을 미리 로드해 연쇄 삭제와 같은 컬렉션에서 작업을 저장한다.
        travelRepository.findDaysWithPhotos(travelId);
        travel.getTravelDays().stream()
                .flatMap(day -> day.getPhotos().stream())
                .map(Photo::getFilePath)
                .forEach(r2DeletionTasks::enqueue);

        // 여행과 사진 삭제, R2 작업 저장은 함께 커밋된다.
        travelRepository.delete(travel);
        log.info("✅ 여행 삭제 DB 작업 완료 - Travel ID: {}", travelId);
    }

    // === 여행 일차 상세 조회 ===
    public TravelDto.DayDetailResponse getTravelDayDetail(Long travelId, Integer dayNumber, User user) {
        TravelDay day = travelDayRepository.findByTravelIdAndDayNumber(travelId, dayNumber)
                .orElseThrow(() -> new IllegalArgumentException("해당 일차 정보를 찾을 수 없습니다."));

        // 권한 검증
        ownershipValidator.validateTravelDayOwner(day, user.getId(), "조회 권한이 없습니다.");

        return new TravelDto.DayDetailResponse(
                day.getId(),
                day.getDayNumber(),
                day.getDate(),
                day.getDayRegion()
        );
    }

    // === 여행 일차 삭제 ===
    @Transactional
    public void deleteTravelDay(Long dayId, User user) {
        userRepository.lockForTravelMutation(user.getId());
        TravelDay day = travelDayRepository.findById(dayId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 일차입니다."));

        // 권한 검증
        ownershipValidator.validateTravelDayOwner(day, user.getId(), "삭제 권한이 없습니다.");

        // 사진들을 명시적으로 조회 (Lazy Loading 해결)
        List<Photo> photos = photoRepository.findByTravelDay(day);

        log.info("🗑️ TravelDay 삭제 시작 - Day ID: {}, 사진 개수: {}", dayId, photos.size());

        // 일차 삭제 전에 Travel 참조 및 삭제할 dayNumber, travelId 저장
        Travel travel = day.getTravel();
        int deletedDayNumber = day.getDayNumber();
        Long travelId = travel.getId();

        // 대표 사진이 이 일차에 있으면 비운다. 지운 사진 ID가 남으면 그 ID를 다시 보내는 여행 수정이 실패한다.
        Long representativePhotoId = travel.getRepresentativePhotoId();
        if (representativePhotoId != null
                && photos.stream().anyMatch(photo -> representativePhotoId.equals(photo.getId()))) {
            travel.updateRepresentativePhoto(null);
        }

        // 사진별 삭제 작업을 같은 트랜잭션에 기록한다. 작업자가 원본과 썸네일을 삭제한다.
        photos.stream()
                .map(Photo::getFilePath)
                .forEach(r2DeletionTasks::enqueue);

        // 사진 먼저 DB에서 삭제 (Cascade 충돌 방지)
        photoRepository.deleteAll(photos);
        photoRepository.flush();

        // TravelDay 삭제
        travelDayRepository.delete(day);
        travelDayRepository.flush();

        log.info("✅ TravelDay 삭제 완료 - Day ID: {}", dayId);

        // 영속성 컨텍스트에서 travel 컬렉션 갱신 (삭제된 day 제거)
        travel.getTravelDays().remove(day);

        // 남은 일차들의 dayNumber 재정렬 (삭제된 일차 이후 번호들을 -1씩 당김)
        List<TravelDay> remainingDays = travelDayRepository.findByTravelId(travelId);
        remainingDays.stream()
                .filter(d -> d.getDayNumber() > deletedDayNumber)
                .forEach(d -> {
                    d.updateDayNumber(d.getDayNumber() - 1);
                    travelDayRepository.save(d);
                    log.info("🔄 일차 번호 재정렬: {} → {}", d.getDayNumber() + 1, d.getDayNumber());
                });

        // 일차 삭제 후 여행의 startDate/endDate 갱신
        updateTravelDates(travel);

        // 대표사진이 이 일차에 있었으면 남은 사진 중 하나로 다시 정한다.
        RepresentativePhotos.fillIfMissing(travel, photoRepository);
    }

    // === 여행 일차 수동 추가  ===
    @Transactional
    public Long addTravelDay(Long travelId, TravelDto.AddDayRequest request, User user) {
        userRepository.lockForTravelMutation(user.getId());
        // 여행 조회 및 권한 확인
        Travel travel = travelRepository.findById(travelId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 여행입니다."));

        ownershipValidator.validateTravelOwner(travel, user.getId(), "권한이 없습니다.");

        // 이미 존재하는 날짜인지 확인
        boolean alreadyExists = travel.getTravelDays().stream()
                .anyMatch(day -> day.getDate().equals(request.getDate()));

        if (alreadyExists) {
            throw new IllegalArgumentException("해당 날짜는 이미 존재합니다.");
        }

        // 새로운 날짜의 dayNumber 계산 (날짜 순서대로 정렬 후 위치 찾기)
        List<TravelDay> sortedDays = travel.getTravelDays().stream()
                .sorted((d1, d2) -> d1.getDate().compareTo(d2.getDate()))
                .collect(Collectors.toList());

        int newDayNumber = 1;
        for (TravelDay day : sortedDays) {
            if (request.getDate().isBefore(day.getDate())) {
                break;
            }
            newDayNumber++;
        }

        // TravelDay 생성
        TravelDay newDay = TravelDay.builder()
                .travel(travel)
                .dayNumber(newDayNumber)
                .date(request.getDate())
                .build();

        TravelDay savedDay = travelDayRepository.save(newDay);

        // 이후 날짜들의 dayNumber 재정렬
        for (TravelDay day : sortedDays) {
            if (day.getDate().isAfter(request.getDate())) {
                day.updateDayNumber(day.getDayNumber() + 1);
            }
        }

        // Travel의 startDate, endDate 업데이트
        LocalDate newStartDate = travel.getStartDate();
        LocalDate newEndDate = travel.getEndDate();

        if (request.getDate().isBefore(travel.getStartDate())) {
            newStartDate = request.getDate();
        }
        if (request.getDate().isAfter(travel.getEndDate())) {
            newEndDate = request.getDate();
        }

        // Travel 엔티티 업데이트
        if (!newStartDate.equals(travel.getStartDate()) || !newEndDate.equals(travel.getEndDate())) {
            travel.updateDates(newStartDate, newEndDate);
        }

        return savedDay.getId();
    }

    // === 여행 일차에 사진 추가 ===
    @Transactional
    public int addPhotosToDay(Long dayId, List<Long> photoIds, User user) {
        userRepository.lockForTravelMutation(user.getId());
        // TravelDay 조회
        TravelDay day = travelDayRepository.findById(dayId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 일차입니다."));

        // 권한 검증
        ownershipValidator.validateTravelDayOwner(day, user.getId(), "권한이 없습니다.");

        // N+1 개선: findById() N번 → findAllById()로 IN절 1번 조회
        List<Photo> photos = photoRepository.findAllById(photoIds);
        Map<Long, Photo> photoMap = photos.stream()
                .collect(Collectors.toMap(Photo::getId, p -> p));

        List<Photo> addedPhotos = new ArrayList<>();

        for (Long photoId : photoIds) {
            Photo photo = photoMap.get(photoId);
            if (photo == null) {
                throw new IllegalArgumentException("ID " + photoId + " 사진을 찾을 수 없습니다.");
            }

            // 사진 소유자 확인
            ownershipValidator.validatePhotoOwner(
                    photo,
                    user.getId(),
                    "본인의 사진만 추가할 수 있습니다."
            );

            Travel sourceTravel = photo.getTravelDay() != null ? photo.getTravelDay().getTravel() : null;

            // 사진을 해당 TravelDay에 추가
            photo.setTravelDay(day);
            addedPhotos.add(photo);
            RepresentativePhotos.afterMove(photoId, sourceTravel, day.getTravel(), photoRepository);
        }

        // 사진 추가 후 dayRegion 업데이트 (재조회 없이 직접 업데이트)
        updateDayRegionFromPhotos(day, addedPhotos);

        return addedPhotos.size();
    }

    // === 여행 로그 생성/수정 ===
    @Transactional
    public Long createTravelLog(Long dayId, TravelDto.LogRequest request, User user) {
        TravelDay day = travelDayRepository.findById(dayId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 일차입니다."));

        // 권한 검증
        ownershipValidator.validateTravelDayOwner(day, user.getId(), "권한이 없습니다.");

        TravelLog log = TravelLog.builder()
                .travelDay(day)
                .content(request.getContent())
                .build();

        return travelLogRepository.save(log).getId();
    }

    @Transactional
    public void updateTravelLog(Long logId, TravelDto.LogRequest request, User user) {
        TravelLog log = travelLogRepository.findById(logId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 일기입니다."));

        // 권한 검증
        ownershipValidator.validateTravelLogOwner(log, user.getId(), "권한이 없습니다.");

        log.updateContent(request.getContent());
    }

    // === 여행 로그 삭제 (신규 추가) ===
    @Transactional
    public void deleteTravelLog(Long logId, User user) {
        TravelLog log = travelLogRepository.findById(logId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 일기입니다."));

        // 권한 검증
        ownershipValidator.validateTravelLogOwner(log, user.getId(), "권한이 없습니다.");

        travelLogRepository.delete(log);
    }

    // === 여행 공유 URL 조회 및 생성 ===
    @Transactional
    public String getOrCreateShareUrl(Long travelId, User user) {
        userRepository.lockForTravelMutation(user.getId());
        // 여행지 존재 여부 확인
        Travel travel = travelRepository.findById(travelId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 여행 기록입니다."));

        // 본인 여부 확인
        ownershipValidator.validateTravelOwner(
                travel,
                user.getId(),
                "해당 여행을 공유할 권한이 없습니다."
        );

        // DB에는 토큰만 저장하고, 프론트 주소는 응답할 때 붙인다.
        // 예전 형식(전체 URL)이면 토큰만 남긴다. 토큰은 그대로라 이미 보낸 링크도 계속 열린다.
        String token = travel.getShareToken();
        if (token == null || token.isBlank()) {
            travel.updateShareToken(UUID.randomUUID().toString());
        } else if (travel.hasLegacyShareUrl()) {
            travel.updateShareToken(token);
        }

        return shareUrlOf(travel);
    }

    private String shareUrlOf(Travel travel) {
        String token = travel.getShareToken();
        return token == null || token.isBlank() ? null : frontendBaseUrl + Travel.SHARE_PATH + token;
    }

    // === 공유 토큰으로 여행 조회  ===
    public TravelDto.DetailResponse getTravelByShareToken(String shareToken) {
        // 프론트 주소가 바뀌어도 링크가 열리도록 주소는 비교하지 않고 토큰으로만 찾는다.
        Travel travel = travelRepository.findFirstByShareTokenOrShareTokenEndingWith(
                        shareToken, Travel.SHARE_PATH + shareToken)
                .orElseThrow(() -> new ResourceNotFoundException("유효하지 않은 공유 URL입니다."));

        // TravelDays + Photos 조회
        travelRepository.findDaysWithPhotos(travel.getId());

        // Photos + Comments 조회
        travelRepository.findPhotosWithComments(travel.getId());

        // TravelLogs 조회
        travelRepository.findDaysWithLogs(travel.getId());

        // 날짜순으로 정렬
        List<TravelDto.TravelDayDetail> sortedDays = travel.getTravelDays().stream()
                .sorted((d1, d2) -> d1.getDate().compareTo(d2.getDate()))
                .map(this::mapToDayDetail)
                .collect(Collectors.toList());

        return TravelDto.DetailResponse.builder()
                .travelId(travel.getId())
                .title(travel.getTitle())
                .trvRegion(travel.getTrvRegion())
                .representativePhotoId(travel.getRepresentativePhotoId())
                .shareUrl(shareUrlOf(travel))
                .startDate(travel.getStartDate())
                .endDate(travel.getEndDate())
                .days(sortedDays)
                .build();
    }

    // --- 헬퍼 메서드: TravelDay의 dayRegion 자동 설정 (개선: 추가된 사진만 고려) ---
    private void updateDayRegionFromPhotos(TravelDay day, List<Photo> photos) {
        log.info("🔍 updateDayRegion 시작 - Day {}, 추가된 사진 개수: {}", day.getDayNumber(), photos.size());

        // 위치 정보가 있는 사진들만 필터링
        List<Photo> photosWithLocation = photos.stream()
                .filter(photo -> photo.getLatitude() != null && photo.getLongitude() != null)
                .collect(Collectors.toList());

        if (photosWithLocation.isEmpty()) {
            log.warn("⚠️ 일차 {} - 위치 정보가 있는 사진이 없음", day.getDayNumber());
            return;
        }

        // 해당 날짜의 사진들 위치 기반으로 가장 많이 등장하는 구/군 찾기
        Map<String, Long> regionCount = photosWithLocation.stream()
                .map(photo -> {
                    GeoCodingService.RegionInfo regionInfo = geoCodingService.getDetailedRegion(
                            photo.getLatitude(),
                            photo.getLongitude()
                    );
                    String region2depth = regionInfo != null ? regionInfo.getRegion2depth() : null;
                    log.info("  🗺️ Photo {} → region2depth: {}", photo.getId(), region2depth);
                    return region2depth;
                })
                .filter(region -> region != null)
                .collect(Collectors.groupingBy(
                        region -> region,
                        Collectors.counting()
                ));

        log.info("📊 regionCount: {}", regionCount);

        String dayRegion = regionCount.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);

        log.info("🎯 최종 dayRegion: {}", dayRegion);

        if (dayRegion != null) {
            day.updateDayRegion(dayRegion);
            log.info("✅ 일차 {} 지역 설정 완료: {}", day.getDayNumber(), dayRegion);
        } else {
            log.warn("⚠️ 일차 {} 지역 설정 실패 - dayRegion이 null", day.getDayNumber());
        }
    }

    // --- 헬퍼 메서드: 여행 날짜 갱신 (일차 삭제 시) ---
    private void updateTravelDates(Travel travel) {
        // Set을 List로 변환
        List<TravelDay> remainingDays = new ArrayList<>(travel.getTravelDays());

        if (remainingDays.isEmpty()) {
            // 모든 일차가 삭제된 경우 여행도 삭제하거나 날짜를 null로 설정
            log.warn("⚠️ 여행 {}의 모든 일차가 삭제됨", travel.getId());
            return;
        }

        // 남은 일차들 중 최소/최대 날짜 찾기
        LocalDate newStartDate = remainingDays.stream()
                .map(TravelDay::getDate)
                .min(LocalDate::compareTo)
                .orElse(travel.getStartDate());

        LocalDate newEndDate = remainingDays.stream()
                .map(TravelDay::getDate)
                .max(LocalDate::compareTo)
                .orElse(travel.getEndDate());

        // 날짜가 변경된 경우에만 업데이트
        if (!newStartDate.equals(travel.getStartDate()) || !newEndDate.equals(travel.getEndDate())) {
            travel.updateDates(newStartDate, newEndDate);
            log.info("📅 여행 {} 날짜 갱신: {} ~ {}", travel.getId(), newStartDate, newEndDate);
        }
    }

    // --- 헬퍼 메서드: Day 엔티티 -> DTO 변환 ---
    private TravelDto.TravelDayDetail mapToDayDetail(TravelDay day) {
        List<TravelDto.PhotoDetail> photoDetails = day.getPhotos().stream()
                .map(photo -> {
                    // 댓글 목록 변환
                    List<TravelDto.CommentDetail> commentDetails = photo.getComments().stream()
                            .map(comment -> TravelDto.CommentDetail.builder()
                                    .commentId(comment.getId())
                                    .content(comment.getContent())
                                    .createdAt(comment.getCreatedDate())
                                    .writerId(comment.getWriter().getId())
                                    .nickname(comment.getWriter().getNickname())
                                    .build())
                            .collect(Collectors.toList());

                    return TravelDto.PhotoDetail.builder()
                            .photoId(photo.getId())
                            .url(photo.getFilePath())
                            .takenAt(photo.getTakenAt())
                            .latitude(photo.getLatitude())
                            .longitude(photo.getLongitude())
                            .region(photo.getRegion())  // 지역 정보 추가
                            .comments(commentDetails) // 댓글 추가
                            .build();
                })
                .collect(Collectors.toList());

        TravelDto.DiaryDetail diaryDetail = null;
        if (!day.getTravelLogs().isEmpty()) {
            // Set의 첨 번째 요소 가져오기
            TravelLog log = day.getTravelLogs().stream().findFirst().orElse(null);
            if (log != null) {
                diaryDetail = TravelDto.DiaryDetail.builder()
                        .logId(log.getId())
                        .content(log.getContent())
                        .logCreated(log.getCreatedDate())
                        .build();
            }
        }

        return TravelDto.TravelDayDetail.builder()
                .dayId(day.getId())
                .dayNumber(day.getDayNumber())
                .date(day.getDate())
                .dayRegion(day.getDayRegion())
                .photos(photoDetails)
                .diary(diaryDetail)
                .build();
    }

    // === 여행 정보 통합 수정 (PATCH) ===
    @Transactional
    public void updateTravel(Long travelId, com.yeogidot.yeogidot.dto.TravelUpdateRequest request, User user) {
        userRepository.lockForTravelMutation(user.getId());
        Travel travel = travelRepository.findById(travelId)
                .orElseThrow(() -> new IllegalArgumentException("여행이 존재하지 않습니다."));

        // 권한 검증
        ownershipValidator.validateTravelOwner(
                travel,
                user.getId(),
                "여행을 수정할 권한이 없습니다."
        );

        boolean replacePhotos = request.getPhotoIds() != null;
        List<TravelDay> existingDays = List.of();
        List<Photo> existingPhotos = List.of();
        List<Photo> finalPhotos = List.of();
        List<Photo> photosToDelete = List.of();
        Set<Long> finalPhotoIds = Set.of();

        // === 1. 검증 단계: 엔티티, DB, R2를 변경하지 않는다. ===
        if (replacePhotos) {
            LinkedHashSet<Long> requestedPhotoIds = request.getPhotoIds().stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));

            existingDays = travelDayRepository.findByTravelId(travelId);
            existingPhotos = existingDays.isEmpty()
                    ? List.of()
                    : photoRepository.findByTravelDayIn(existingDays);

            Map<Long, Photo> existingPhotoMap = existingPhotos.stream()
                    .collect(Collectors.toMap(Photo::getId, photo -> photo));

            List<Photo> validatedFinalPhotos = new ArrayList<>();
            Map<Long, Photo> finalPhotoMap = new HashMap<>();

            for (Long photoId : requestedPhotoIds) {
                Photo photo = existingPhotoMap.get(photoId);
                if (photo == null) {
                    photo = photoRepository.findById(photoId)
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "사진 ID " + photoId + "를 찾을 수 없습니다."
                            ));
                }

                ownershipValidator.validatePhotoOwner(
                        photo,
                        user.getId(),
                        "본인의 사진만 추가할 수 있습니다. 사진 ID: " + photoId
                );

                validatedFinalPhotos.add(photo);
                finalPhotoMap.put(photoId, photo);
            }

            if (request.getRepresentativePhotoId() != null) {
                Long representativePhotoId = request.getRepresentativePhotoId();
                Photo representativePhoto = finalPhotoMap.get(representativePhotoId);

                if (representativePhoto == null) {
                    representativePhoto = photoRepository.findById(representativePhotoId)
                            .orElseThrow(() -> new IllegalArgumentException("대표 사진이 존재하지 않습니다."));
                    ownershipValidator.validatePhotoOwner(
                            representativePhoto,
                            user.getId(),
                            "본인의 사진만 대표 사진으로 설정할 수 있습니다."
                    );
                    throw new IllegalArgumentException("이 여행에 속하지 않는 사진은 대표 사진으로 설정할 수 없습니다.");
                }
            }

            finalPhotos = validatedFinalPhotos;
            finalPhotoIds = new LinkedHashSet<>(requestedPhotoIds);
            Set<Long> requestedIdsForDeletion = finalPhotoIds;
            photosToDelete = existingPhotos.stream()
                    .filter(photo -> !requestedIdsForDeletion.contains(photo.getId()))
                    .collect(Collectors.toList());

            log.info(
                    "🔄 사진 업데이트 검증 완료 - Travel ID: {}, 유지/최종: {}, 삭제: {}",
                    travelId,
                    finalPhotoIds,
                    photosToDelete.stream().map(Photo::getId).collect(Collectors.toSet())
            );
        } else if (request.getRepresentativePhotoId() != null) {
            Photo representativePhoto = photoRepository.findById(request.getRepresentativePhotoId())
                    .orElseThrow(() -> new IllegalArgumentException("대표 사진이 존재하지 않습니다."));

            ownershipValidator.validatePhotoOwner(
                    representativePhoto,
                    user.getId(),
                    "본인의 사진만 대표 사진으로 설정할 수 있습니다."
            );

            if (representativePhoto.getTravelDay() == null ||
                    !representativePhoto.getTravelDay().getTravel().getId().equals(travelId)) {
                throw new IllegalArgumentException("이 여행에 속하지 않는 사진은 대표 사진으로 설정할 수 없습니다.");
            }
        }

        // === 2. 변경 단계: 모든 검증이 성공한 뒤 DB와 삭제 작업을 함께 저장한다. ===
        if (request.getTitle() != null) {
            travel.updateTitle(request.getTitle());
        }

        if (replacePhotos) {
            for (Photo photo : photosToDelete) {
                r2DeletionTasks.enqueue(photo.getFilePath());
                photo.setTravelDay(null);
                photoRepository.delete(photo);
                log.info("🗑️ DB 사진 삭제 예약: Photo ID {}", photo.getId());
            }

            NavigableMap<LocalDate, List<Photo>> photosByDate = groupPhotosByDate(finalPhotos, null);
            Map<LocalDate, TravelDay> dayMap = new HashMap<>();
            List<TravelDay> obsoleteDays = new ArrayList<>();
            // 사진이 없어져도 일기가 있는 일차는 지우지 않는다(일차 삭제 시 일기도 cascade로 삭제된다).
            List<TravelDay> diaryOnlyDays = new ArrayList<>();
            for (TravelDay existingDay : existingDays) {
                if (photosByDate.containsKey(existingDay.getDate())) {
                    dayMap.put(existingDay.getDate(), existingDay);
                } else if (!existingDay.getTravelLogs().isEmpty()) {
                    diaryOnlyDays.add(existingDay);
                } else {
                    obsoleteDays.add(existingDay);
                }
            }

            if (!finalPhotos.isEmpty()) {
                if (existingDays.size() == 1 && dayMap.isEmpty()) {
                    TravelDay previousDay = existingDays.getFirst();
                    LocalDate firstDate = photosByDate.firstKey();
                    boolean keepsUndatedPhoto = photosByDate.get(firstDate).stream()
                            .anyMatch(photo -> photo.getTakenAt() == null && photo.getTravelDay() != null
                                    && previousDay.getId().equals(photo.getTravelDay().getId()));
                    if (keepsUndatedPhoto) {
                        // 촬영일이 정해져도 기존 사진과 함께 작성한 일기를 유지한다.
                        previousDay.updateDate(firstDate);
                        dayMap.put(firstDate, previousDay);
                        obsoleteDays.remove(previousDay);
                        diaryOnlyDays.remove(previousDay);
                    }
                }

                for (var entry : photosByDate.entrySet()) {
                    LocalDate date = entry.getKey();
                    TravelDay day = dayMap.get(date);
                    if (day == null) {
                        day = TravelDay.builder()
                                .travel(travel)
                                .dayNumber(1)
                                .date(date)
                                .build();
                        travelDayRepository.save(day);
                        dayMap.put(date, day);
                    }
                    for (Photo photo : entry.getValue()) {
                        photo.setTravelDay(day);
                        photoRepository.save(photo);
                    }
                    updateDayRegionFromPhotos(day, entry.getValue());
                }

                Map<String, Long> travelRegionCount = finalPhotos.stream()
                        .filter(photo -> photo.getLatitude() != null && photo.getLongitude() != null)
                        .map(photo -> geoCodingService.getRegionFromCoordinates(
                                photo.getLatitude(),
                                photo.getLongitude()
                        ))
                        .filter(Objects::nonNull)
                        .collect(Collectors.groupingBy(region -> region, Collectors.counting()));

                String newTravelRegion = travelRegionCount.entrySet().stream()
                        .max(Map.Entry.comparingByValue())
                        .map(Map.Entry::getKey)
                        .orElse("미지정");
                travel.updateTrvRegion(newTravelRegion);
            } else {
                log.warn("⚠️ 모든 사진이 삭제되었습니다. 여행 ID: {}", travelId);
            }

            // 사진이 있는 일차와 일기만 남은 일차를 날짜순으로 다시 번호 매기고 여행 기간을 맞춘다.
            List<TravelDay> keptDays = new ArrayList<>(dayMap.values());
            keptDays.addAll(diaryOnlyDays);
            keptDays.sort(Comparator.comparing(TravelDay::getDate));
            for (int i = 0; i < keptDays.size(); i++) {
                keptDays.get(i).updateDayNumber(i + 1);
            }
            if (!keptDays.isEmpty()) {
                travel.updateDates(keptDays.getFirst().getDate(), keptDays.getLast().getDate());
            }

            if (!obsoleteDays.isEmpty()) {
                // 유지하는 사진의 일차 변경을 먼저 반영해 연쇄 삭제를 방지한다.
                photoRepository.flush();
                travelDayRepository.deleteAll(obsoleteDays);
            }

            if (request.getRepresentativePhotoId() != null) {
                travel.updateRepresentativePhoto(request.getRepresentativePhotoId());
            } else if (travel.getRepresentativePhotoId() != null &&
                    !finalPhotoIds.contains(travel.getRepresentativePhotoId())) {
                travel.updateRepresentativePhoto(null);
            }
        } else if (request.getRepresentativePhotoId() != null) {
            travel.updateRepresentativePhoto(request.getRepresentativePhotoId());
        }

        // 대표사진이 빠졌으면 남은 사진 중 하나로 다시 정한다.
        RepresentativePhotos.fillIfMissing(travel, photoRepository);

        log.info("✅ 여행 수정 DB 작업 완료 - Travel ID: {}", travelId);
    }
}
