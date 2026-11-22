package com.deekshith.logipulse.shipment;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side for shipments. Returns the persisted projection as stored; never derives state.
 * Every method takes the authenticated tenant id explicitly.
 */
@Service
public class ShipmentReadService {

	private final ShipmentReadRepository shipments;

	ShipmentReadService(ShipmentReadRepository shipments) {
		this.shipments = shipments;
	}

	public record PageResult(List<ShipmentView> content, int page, int size, long totalElements, long totalPages,
			String sort) {
	}

	public record SummaryResult(long totalShipments, Map<String, Long> byState, long withExpectedDelivery,
			long withIgnoredEvents) {
	}

	@Transactional(readOnly = true)
	public ShipmentView get(UUID tenantId, String shipmentRef) {
		return shipments.findByRef(tenantId, shipmentRef).orElseThrow(ShipmentNotFoundException::new);
	}

	@Transactional(readOnly = true)
	public PageResult list(UUID tenantId, ShipmentQuery query) {
		ShipmentReadRepository.Page page = shipments.find(tenantId, query);
		long totalPages = (page.totalElements() + query.size() - 1) / query.size();
		return new PageResult(page.content(), query.page(), query.size(), page.totalElements(), totalPages,
				query.sortField().name() + "," + (query.descending() ? "desc" : "asc"));
	}

	@Transactional(readOnly = true)
	public SummaryResult summary(UUID tenantId) {
		ShipmentReadRepository.Summary s = shipments.summarize(tenantId);
		Map<String, Long> byState = new LinkedHashMap<>();
		for (ShipmentState state : ShipmentState.values()) {
			byState.put(state.name(), s.byState().get(state));
		}
		return new SummaryResult(s.total(), byState, s.withExpectedDelivery(), s.withIgnoredEvents());
	}

}
