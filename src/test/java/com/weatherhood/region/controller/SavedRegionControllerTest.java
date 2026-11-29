package com.weatherhood.region.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.region.dto.DefaultLocationRequest;
import com.weatherhood.region.dto.DefaultLocationResponse;
import com.weatherhood.region.dto.RegionInfo;
import com.weatherhood.region.dto.RegionOrderRequest;
import com.weatherhood.region.dto.RegionResponse;
import com.weatherhood.region.dto.SavedLocations;
import com.weatherhood.region.service.SavedRegionService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** 저장 지역 서비스 대역으로 현재 사용자 요청의 전달과 응답 구성을 검증한다. */
class SavedRegionControllerTest {
    private static final UUID USER_ID = UUID.fromString("276e183a-fc4b-4145-abf8-32ec15d6cbc1");
    private static final RegionInfo FIRST = new RegionInfo("r1", "삼평동");
    private static final RegionInfo SECOND = new RegionInfo("r2", "백현동");

    private final SessionIdentity identity = new SessionIdentity(USER_ID, "session-hash");
    private final SavedRegionService service = mock(SavedRegionService.class);
    private final SavedRegionController controller = new SavedRegionController(service);

    @Test
    void readsCurrentUsersOrderedRegionsAndDefault() {
        when(service.getSavedLocations(USER_ID)).thenReturn(new SavedLocations(List.of(FIRST, SECOND), FIRST));

        var response = controller.getSavedLocations(identity);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().data().items()).containsExactly(
                new RegionResponse("r1", "삼평동"), new RegionResponse("r2", "백현동"));
        assertThat(response.getBody().data().defaultLocation())
                .isEqualTo(new DefaultLocationResponse("saved_region", new RegionResponse("r1", "삼평동")));
    }

    @Test
    void returnsUpdatedListsWhenAddingAndDeletingTheRequestedRegion() {
        when(service.addSavedRegion(USER_ID, "r1")).thenReturn(new SavedLocations(List.of(FIRST), null));
        when(service.deleteSavedRegion(USER_ID, "r1")).thenReturn(new SavedLocations(List.of(), null));

        var added = controller.addSavedRegion(identity, "r1");
        var removed = controller.deleteSavedRegion(identity, "r1");

        assertThat(added.getBody().data().items()).containsExactly(new RegionResponse("r1", "삼평동"));
        assertThat(removed.getBody().data().items()).isEmpty();
        assertThat(removed.getBody().data().defaultLocation())
                .isEqualTo(new DefaultLocationResponse("current_location", null));
    }

    @Test
    void forwardsRequestedOrderAndReturnsTheNewOrder() {
        var ids = List.of("r2", "r1");
        when(service.reorderSavedRegions(USER_ID, ids)).thenReturn(new SavedLocations(List.of(SECOND, FIRST), FIRST));

        var response = controller.reorderSavedRegions(identity, new RegionOrderRequest(ids));

        assertThat(response.getBody().data().items()).extracting(RegionResponse::id).containsExactly("r2", "r1");
    }

    @Test
    void forwardsDefaultModeAndIdForCurrentUser() {
        when(service.updateDefaultLocation(USER_ID, "saved_region", "r2"))
                .thenReturn(new SavedLocations(List.of(FIRST, SECOND), SECOND));

        var response = controller.updateDefaultLocation(identity, new DefaultLocationRequest("saved_region", "r2"));

        assertThat(response.getBody().data().defaultLocation())
                .isEqualTo(new DefaultLocationResponse("saved_region", new RegionResponse("r2", "백현동")));
    }
}
