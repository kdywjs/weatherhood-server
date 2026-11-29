package com.weatherhood.region.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.region.client.KakaoRegionClient;
import com.weatherhood.region.dto.RegionInfo;
import com.weatherhood.region.dto.RegionSearchItemResponse;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;

/** 저장소와 좌표 공급 대역으로 행정동 검색, 입력 검증과 조회 실패 처리를 검증한다. */
class RegionServiceTest {
    private static final String ADMIN_CODE = "4113510900";
    private static final WeatherRegion SUPPORTED =
            new WeatherRegion("r1", "경기도 성남시 삼평동", true, 62, 123, null, null);
    private static final WeatherRegion UNSUPPORTED =
            new WeatherRegion("r2", "제공 범위 밖", false, null, null, null, null);

    private final WeatherRegionRepository regions = mock(WeatherRegionRepository.class);
    private final KakaoRegionClient kakao = mock(KakaoRegionClient.class);
    private final RegionService service = new RegionService(regions, kakao);

    @Test
    void preservesInternalSpacesEscapesLikeOperatorsAndReturnsSliceMetadata() {
        var page = PageRequest.of(2, 20);
        var item = new RegionSearchItemResponse("r1", "경기도 성남시 삼평동", "삼평동", "성남시 삼평동");
        when(regions.searchByName("%삼  평!!!%!_%", "삼  평!%_", page))
                .thenReturn(new SliceImpl<>(List.of(item), page, true));

        var result = service.searchRegions("  삼  평!%_  ", 2);

        assertThat(result.items()).containsExactly(item);
        assertThat(result.page()).isEqualTo(2);
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    void validatesSearchLengthByCodePointAndRejectsInvalidPagesBeforeQuerying() {
        assertThatThrownBy(() -> service.searchRegions(null, 0))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        for (int page : List.of(-1, 10001)) {
            assertThatThrownBy(() -> service.searchRegions("삼평동", page))
                    .isInstanceOfSatisfying(ApplicationException.class,
                            exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        }
        for (String text : List.of(" 🗺 ", "동".repeat(101))) {
            assertThatThrownBy(() -> service.searchRegions(text, 0))
                    .isInstanceOfSatisfying(ApplicationException.class,
                            exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        }
        verifyNoInteractions(regions, kakao);
    }

    @Test
    void returnsInternalIdentityAndDistinguishesMissingFromUnsupportedRegions() {
        when(regions.findById("r1")).thenReturn(Optional.of(SUPPORTED));
        when(regions.findById("r2")).thenReturn(Optional.of(UNSUPPORTED));

        assertThat(service.getRegion("r1")).isEqualTo(new RegionInfo("r1", "경기도 성남시 삼평동"));
        assertThatThrownBy(() -> service.getRegion("missing"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.REGION_NOT_FOUND));
        assertThatThrownBy(() -> service.getRegion("r2"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.UNSUPPORTED_REGION));
    }

    @ParameterizedTest
    @CsvSource({"NaN,127", "37,Infinity", "-91,127", "91,127", "37,-181", "37,181"})
    void rejectsInvalidCoordinatesBeforeCallingProvider(double latitude, double longitude) {
        assertThatThrownBy(() -> service.resolveCoordinates(latitude, longitude))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        verifyNoInteractions(kakao, regions);
    }

    @Test
    void resolvesCoordinatesToAnExistingSupportedInternalRegion() {
        when(kakao.fetchAdministrativeCode(37.4, 127.1)).thenReturn(ADMIN_CODE);
        when(regions.findByAdminCode(ADMIN_CODE)).thenReturn(Optional.of(SUPPORTED));

        assertThat(service.resolveCoordinates(37.4, 127.1)).isEqualTo(new RegionInfo("r1", "경기도 성남시 삼평동"));
    }

    @Test
    void distinguishesMissingCoordinateMappingFromUnsupportedRegion() {
        when(kakao.fetchAdministrativeCode(37.4, 127.1)).thenReturn(ADMIN_CODE);
        when(regions.findByAdminCode(ADMIN_CODE)).thenReturn(Optional.empty()).thenReturn(Optional.of(UNSUPPORTED));

        assertThatThrownBy(() -> service.resolveCoordinates(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.REGION_MAPPING_UNAVAILABLE));
        assertThatThrownBy(() -> service.resolveCoordinates(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.UNSUPPORTED_REGION));
    }
}
