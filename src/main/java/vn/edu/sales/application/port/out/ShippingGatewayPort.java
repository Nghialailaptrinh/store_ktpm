package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Shipment;
import vn.edu.sales.domain.model.ShippingAddress;
import vn.edu.sales.domain.model.ShippingQuote;

import java.math.BigDecimal;
import java.util.Optional;

public interface ShippingGatewayPort {

    ShippingQuote requestFeeQuote(String destinationAddress, int itemCount);

    Shipment createOrGetShipment(Long orderId, String orderCode, ShippingAddress address, BigDecimal quotedFeeVnd);

    Optional<Shipment> fetchShipmentByOrderCode(Long orderId, String orderCode);
}
