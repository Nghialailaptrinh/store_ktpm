package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.LegacyOrderSnapshot;

import java.util.Optional;

public interface LegacyOrderGatewayPort {

    Optional<LegacyOrderSnapshot> fetchLegacyOrder(String legacyOrderCode);
}
