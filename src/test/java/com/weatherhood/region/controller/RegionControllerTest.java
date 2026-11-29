package com.weatherhood.region.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.weatherhood.region.dto.RegionInfo;
import com.weatherhood.region.dto.RegionResponse;
import com.weatherhood.region.dto.RegionSearch;
import com.weatherhood.region.dto.RegionSearchItemResponse;
import com.weatherhood.region.dto.ResolveRegionRequest;
import com.weatherhood.region.service.RegionService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** 지역 서비스 대역으로 검색·지역 조회·좌표 변환 API의 응답을 검증한다. */
class RegionControllerTest {
    private final RegionService service = mock(RegionService.class);
    private final RegionController controller = new RegionController(service);

    @Test
    void exposesSearchDisplayNamesAndPagination() {
        var item = new RegionSearchItemResponse("r1", "경기도 성남시 삼평동", "삼평동", "성남시 삼평동");
        when(service.searchRegions("삼평", 3)).thenReturn(new RegionSearch(List.of(item), 3, true));

        var response = controller.searchRegions("삼평", 3);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().error()).isNull();
        assertThat(response.getBody().data().items()).containsExactly(item);
        assertThat(response.getBody().data().page()).isEqualTo(3);
        assertThat(response.getBody().data().hasNext()).isTrue();
    }

    @Test
    void exposesTheInternalRegionIdAndName() {
        when(service.getRegion("r1")).thenReturn(new RegionInfo("r1", "경기도 성남시 삼평동"));

        var response = controller.getRegion("r1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().data()).isEqualTo(new RegionResponse("r1", "경기도 성남시 삼평동"));
    }

    @Test
    void resolvesCoordinatesWithoutCachingOrExposingThemInRequestDiagnostics() {
        var request = new ResolveRegionRequest(37.4, 127.1);
        when(service.resolveCoordinates(37.4, 127.1)).thenReturn(new RegionInfo("r1", "경기도 성남시 삼평동"));

        var response = controller.resolveCoordinates(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().data()).isEqualTo(new RegionResponse("r1", "경기도 성남시 삼평동"));
        assertThat(request.toString()).doesNotContain("37.4", "127.1");
    }
}
