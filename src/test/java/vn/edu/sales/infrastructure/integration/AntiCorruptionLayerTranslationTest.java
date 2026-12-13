package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.PaymentGatewayPort;
import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.PaymentStatus;
import vn.edu.sales.domain.model.ShipmentStatus;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AntiCorruptionLayerTranslationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void shippingAclConvertsXuToVndMapsAllStatusesIgnoresExtraFieldsAndRejectsInvalidValues() throws Exception {
        var node = json.readTree("""
                {
                  "shipping_fee": 3250000,
                  "currency_unit": "XU",
                  "extra_carrier_field_v3": {"route": "HAN-SGN"}
                }
                """);
        assertThat(ShippingAclAdapter.convertProviderFeeToVnd(node))
                .isEqualByComparingTo(new BigDecimal("32500.00"));

        assertThat(ShippingAclAdapter.mapProviderStatus("WAITING_PICKUP")).isEqualTo(ShipmentStatus.PENDING);
        assertThat(ShippingAclAdapter.mapProviderStatus("IN_TRANSIT")).isEqualTo(ShipmentStatus.SHIPPING);
        assertThat(ShippingAclAdapter.mapProviderStatus("SUCCESS")).isEqualTo(ShipmentStatus.DELIVERED);
        assertThat(ShippingAclAdapter.mapProviderStatus("RETURNED")).isEqualTo(ShipmentStatus.RETURNED);

        assertThatThrownBy(() -> ShippingAclAdapter.mapProviderStatus("LOST_IN_SPACE"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShippingAclAdapter.convertProviderFeeToVnd(
                json.readTree("{\"shipping_fee\":-100,\"currency_unit\":\"XU\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShippingAclAdapter.convertProviderFeeToVnd(
                json.readTree("{\"shipping_fee\":1000,\"currency_unit\":\"BTC\"}")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void paymentAclValidatesSettledAndDeclinedResponsesAndRejectsMalformedPayloads() throws Exception {
        assertThatThrownBy(() -> PaymentAclAdapter.translateChargeResponse(json.readTree("""
                {"provider_tx_id":"TX","iso_currency":"VND","approved_amount_minor":100.1,"tx_state":"SETTLED"}
                """))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentAclAdapter.translateChargeResponse(json.readTree("""
                {"provider_tx_id":"TX","tx_state":"DECLINED"}
                """))).isInstanceOf(IllegalArgumentException.class);
        PaymentGatewayPort.ChargeOutcome settled = PaymentAclAdapter.translateChargeResponse(json.readTree("""
                {
                  "provider_tx_id": "TX-998877",
                  "approved_amount_minor": 45000000,
                  "iso_currency": "VND",
                  "tx_state": "SETTLED",
                  "new_gateway_metadata": "ignored"
                }
                """));
        assertThat(settled.status()).isEqualTo(PaymentStatus.CONFIRMED);
        assertThat(settled.providerTransactionId()).isEqualTo("TX-998877");
        assertThat(settled.approvedAmountVnd()).isEqualByComparingTo(new BigDecimal("450000.00"));
        assertThat(settled.currency()).isEqualTo("VND");

        PaymentGatewayPort.ChargeOutcome declined = PaymentAclAdapter.translateChargeResponse(json.readTree("""
                {
                  "provider_tx_id": "TX-DEC-11",
                  "approved_amount_minor": 0,
                  "iso_currency": "VND",
                  "tx_state": "DECLINED",
                  "decline_code": "INSUFFICIENT_FUNDS"
                }
                """));
        assertThat(declined.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(declined.declineReason()).isEqualTo("INSUFFICIENT_FUNDS");

        // HTTP 200 without provider_tx_id or unknown tx_state MUST be rejected!
        assertThatThrownBy(() -> PaymentAclAdapter.translateChargeResponse(
                json.readTree("{\"tx_state\":\"SETTLED\",\"approved_amount_minor\":1000}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentAclAdapter.translateChargeResponse(
                json.readTree("{\"provider_tx_id\":\"TX-1\",\"tx_state\":\"MYSTERY\"}")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void legacyOrderAclTranslatesVietnameseContractIgnoresExtraFieldsAndRejectsCorruptAmounts() throws Exception {
        LegacyOrderSnapshot snap = LegacyOrderAclAdapter.translateLegacyOrder(json.readTree("""
                {
                  "MaDon": "LEG-2025-88",
                  "KhachHang": {"HoTen": "Phạm Minh Khoa", "DienThoai": "0988111222"},
                  "TongTien": "2150000",
                  "TrangThai": "HOAN_TAT",
                  "NguonHeThong": "LEGACY_SHOP_V1",
                  "TruongMoiBoSung": 12345
                }
                """));
        assertThat(snap.sourceSystem()).isEqualTo("LEGACY_SHOP_V1");
        assertThat(snap.orderReference()).isEqualTo("LEG-2025-88");
        assertThat(snap.customerName()).isEqualTo("Phạm Minh Khoa");
        assertThat(snap.customerPhone()).isEqualTo("0988111222");
        assertThat(snap.totalAmountVnd()).isEqualByComparingTo(new BigDecimal("2150000.00"));
        assertThat(snap.mappedStatus()).isEqualTo(OrderStatus.COMPLETED);

        assertThat(LegacyOrderAclAdapter.mapLegacyStatus("CHO_XU_LY")).isEqualTo(OrderStatus.PENDING);
        assertThat(LegacyOrderAclAdapter.mapLegacyStatus("DANG_GIAO")).isEqualTo(OrderStatus.SHIPPING);
        assertThat(LegacyOrderAclAdapter.mapLegacyStatus("DA_HUY")).isEqualTo(OrderStatus.CANCELLED);

        assertThatThrownBy(() -> LegacyOrderAclAdapter.translateLegacyOrder(
                json.readTree("{\"MaDon\":\"L1\",\"KhachHang\":\"A\",\"TongTien\":\"not-a-number\",\"TrangThai\":\"HOAN_TAT\"}")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
