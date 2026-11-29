package com.weatherhood.region.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 공개 지역 검색의 행정동 식별 정보와 두 줄 표시용 이름.
 *
 * @param id             내부 행정동 ID
 * @param name           기존 전체 지역명
 * @param shortName      읍·면·동 이름
 * @param displayAddress 상위 행정구역과 읍·면·동을 포함한 주소
 */
public record RegionSearchItemResponse(
        @Schema(example = "aba50860-2f07-56d0-893c-de8ef3c87701") String id,
        @Schema(example = "경기도 안산시상록구 일동") String name,
        @Schema(example = "일동") String shortName,
        @Schema(example = "안산시 상록구 일동") String displayAddress) {
}
