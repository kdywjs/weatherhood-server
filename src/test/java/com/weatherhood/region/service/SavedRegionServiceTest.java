package com.weatherhood.region.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.entity.UserAccount;
import com.weatherhood.auth.repository.UserAccountRepository;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.region.dto.RegionInfo;
import com.weatherhood.region.entity.SavedRegion;
import com.weatherhood.region.repository.SavedRegionRepository;
import com.weatherhood.today.entity.WeatherRegion;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

/** 저장소 대역으로 사용자별 저장 지역의 순서, 기본 지역과 변경 제약을 검증한다. */
class SavedRegionServiceTest {
    private static final UUID USER_ID = UUID.fromString("276e183a-fc4b-4145-abf8-32ec15d6cbc1");
    private static final WeatherRegion FIRST = region("first");
    private static final WeatherRegion SECOND = region("second");
    private static final WeatherRegion THIRD = region("third");

    private final UserAccountRepository users = mock(UserAccountRepository.class);
    private final SavedRegionRepository saved = mock(SavedRegionRepository.class);
    private final RegionService regions = mock(RegionService.class);
    private final UserAccount user = new UserAccount() {
    };
    private final SavedRegionService service = new SavedRegionService(users, saved, regions);
    private final SavedRegion first = new SavedRegion(USER_ID, FIRST, 0);
    private final SavedRegion second = new SavedRegion(USER_ID, SECOND, 1);
    private final List<SavedRegion> items = new ArrayList<>(List.of(first, second));

    @BeforeEach
    void configureStoredUserAndRegions() {
        when(users.findLockedById(USER_ID)).thenReturn(Optional.of(user));
        when(saved.findOrderedByUserId(USER_ID)).thenReturn(items);
    }

    @Test
    void locksUserBeforeReadingOrderedRegionsAndReturnsStoredDefault() {
        user.updateDefaultRegion(SECOND.id());

        var result = service.getSavedLocations(USER_ID);

        var calls = inOrder(users, saved);
        calls.verify(users).findLockedById(USER_ID);
        calls.verify(saved).findOrderedByUserId(USER_ID);
        assertThat(result.items()).containsExactly(RegionInfo.from(FIRST), RegionInfo.from(SECOND));
        assertThat(result.defaultRegion()).isEqualTo(RegionInfo.from(SECOND));
    }

    @Test
    void rejectsMissingAccountBeforeAccessingSavedRegions() {
        when(users.findLockedById(USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getSavedLocations(USER_ID))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));
        verifyNoInteractions(saved, regions);
    }

    @Test
    void addsNewRegionAtEndAndLeavesCurrentLocationAsDefault() {
        when(regions.findSupportedRegion(THIRD.id())).thenReturn(THIRD);
        when(saved.save(any(SavedRegion.class))).thenAnswer(call -> call.getArgument(0));

        var result = service.addSavedRegion(USER_ID, THIRD.id());

        assertThat(result.items()).containsExactly(RegionInfo.from(FIRST), RegionInfo.from(SECOND),
                RegionInfo.from(THIRD));
        assertThat(result.defaultRegion()).isNull();
        assertThat(ReflectionTestUtils.getField(items.getLast(), "position")).isEqualTo(2);
        assertThat(ReflectionTestUtils.getField(items.getLast(), "userId")).isEqualTo(USER_ID);
    }

    @Test
    void rejectsEleventhRegionButTreatsAnExistingRegionAsIdempotentAtCapacity() {
        IntStream.range(2, 10).forEach(index -> items.add(new SavedRegion(USER_ID, region("r" + index), index)));

        assertThat(service.addSavedRegion(USER_ID, FIRST.id()).items()).hasSize(10);
        verifyNoInteractions(regions);

        when(regions.findSupportedRegion(THIRD.id())).thenReturn(THIRD);
        assertThatThrownBy(() -> service.addSavedRegion(USER_ID, THIRD.id()))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.SAVED_REGION_LIMIT));
    }

    @Test
    void removingTheDefaultResetsItAndCompactsPositions() {
        user.updateDefaultRegion(FIRST.id());

        var result = service.deleteSavedRegion(USER_ID, FIRST.id());

        verify(saved).deleteAll(List.of(first));
        assertThat(result.items()).containsExactly(RegionInfo.from(SECOND));
        assertThat(result.defaultRegion()).isNull();
        assertThat(user.defaultRegionId()).isNull();
        assertThat(ReflectionTestUtils.getField(second, "position")).isEqualTo(0);
    }

    @Test
    void deletingAnAbsentRegionPreservesTheDefault() {
        user.updateDefaultRegion(SECOND.id());

        var result = service.deleteSavedRegion(USER_ID, "absent");

        assertThat(result.items()).containsExactly(RegionInfo.from(FIRST), RegionInfo.from(SECOND));
        assertThat(result.defaultRegion()).isEqualTo(RegionInfo.from(SECOND));
    }

    @Test
    void reordersTheExactSetAndUpdatesStoredPositions() {
        var result = service.reorderSavedRegions(USER_ID, List.of(SECOND.id(), FIRST.id()));

        assertThat(result.items()).containsExactly(RegionInfo.from(SECOND), RegionInfo.from(FIRST));
        assertThat(ReflectionTestUtils.getField(second, "position")).isEqualTo(0);
        assertThat(ReflectionTestUtils.getField(first, "position")).isEqualTo(1);
    }

    @Test
    void rejectsMissingDuplicateAndForeignIdsWithoutChangingStoredPositions() {
        for (var order : List.of(List.of("first"), List.of("first", "first"), List.of("first", "foreign"))) {
            assertThatThrownBy(() -> service.reorderSavedRegions(USER_ID, order))
                    .isInstanceOfSatisfying(ApplicationException.class,
                            exception -> assertThat(exception.code()).isEqualTo(ErrorCode.REGION_ORDER_CONFLICT));
        }
        assertThat(ReflectionTestUtils.getField(first, "position")).isEqualTo(0);
        assertThat(ReflectionTestUtils.getField(second, "position")).isEqualTo(1);
    }

    @Test
    void selectsSavedDefaultAndCanResetToCurrentLocation() {
        assertThat(service.updateDefaultLocation(USER_ID, "saved_region", FIRST.id()).defaultRegion())
                .isEqualTo(RegionInfo.from(FIRST));
        assertThat(user.defaultRegionId()).isEqualTo(FIRST.id());

        assertThat(service.updateDefaultLocation(USER_ID, "current_location", null).defaultRegion()).isNull();
        assertThat(user.defaultRegionId()).isNull();
    }

    @ParameterizedTest
    @CsvSource(value = {"current_location|first", "saved_region|null", "saved_region|' '", "unknown|first"},
            delimiter = '|', nullValues = "null")
    void rejectsInconsistentDefaultLocationInputs(String type, String id) {
        assertThatThrownBy(() -> service.updateDefaultLocation(USER_ID, type, id))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }

    @Test
    void rejectsDefaultRegionThatHasNotBeenSaved() {
        assertThatThrownBy(() -> service.updateDefaultLocation(USER_ID, "saved_region", THIRD.id()))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.DEFAULT_REGION_NOT_SAVED));
    }

    private static WeatherRegion region(String id) {
        return new WeatherRegion(id, "지역 " + id, true, 62, 123, null, null);
    }
}
