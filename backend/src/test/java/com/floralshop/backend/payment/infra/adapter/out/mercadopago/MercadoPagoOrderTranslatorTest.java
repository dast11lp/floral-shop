package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// La traducción de una order de Mercado Pago a un GatewayStatus (ADR 0016, D.4, A.18, A.20, A.22 y F, "El adaptador
// de la pasarela", puntos 1 y 4). Java puro: el JSON tiene la forma vista en el sandbox (H, comprobaciones del
// 2026-11-21 y del 2026-11-22), con ids inventados.
class MercadoPagoOrderTranslatorTest {

    // La order de prueba se creó a las 10:00 UTC y vence a los 15 minutos: 10:15:00.
    private static final String CREATED = "2026-11-22T10:00:00.000Z";
    private static final Instant EXPIRY = Instant.parse("2026-11-22T10:15:00Z");
    private static final String FIFTY = "a".repeat(50);

    private static GatewayStatus translate(String json) {
        return translation(json, EXPIRY.plusSeconds(3600)).status();
    }

    private static MercadoPagoOrderTranslator.Translation translation(String json, Instant now) {
        JsonNode order = JsonMapper.shared().readTree(json);
        return new MercadoPagoOrderTranslator(Clock.fixed(now, ZoneOffset.UTC)).translate(order);
    }

    // Una order con estado, detalle (null = sin la clave) y las transacciones que se pasen.
    private static String order(String status, String detail, String transactions) {
        return "{\"id\":\"ORDTST01ABC\",\"status\":" + quoted(status)
                + (detail == null ? "" : ",\"status_detail\":" + quoted(detail))
                + ",\"created_date\":\"" + CREATED + "\",\"expiration_time\":\"PT15M\",\"total_amount\":\"98000\""
                + (transactions == null ? "" : ",\"transactions\":{\"payments\":[" + transactions + "]}") + "}";
    }

    private static String order(String status, String detail) {
        return order(status, detail, "");
    }

    // Un texto JSON con todo lo que no es ASCII imprimible escrito como escape de JSON (barra, u y cuatro dígitos):
    // así se puede probar un carácter nulo o un surrogate suelto tal como los mandaría Mercado Pago.
    private static String quoted(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c >= 0x20 && c < 0x7f) {
                out.append(c);
            } else {
                out.append(String.format("\\u%04x", (int) c));
            }
        }
        return out.append('"').toString();
    }

    private static String tx(String status, String detail, String amount, String paidAmount) {
        return "{\"id\":\"PAYTST01\",\"status\":\"" + status + "\",\"status_detail\":\"" + detail + "\""
                + (amount == null ? "" : ",\"amount\":\"" + amount + "\"")
                + (paidAmount == null ? "" : ",\"paid_amount\":\"" + paidAmount + "\"") + "}";
    }

    private static final String APPROVED_TX = tx("processed", "accredited", "98000", "98000");
    private static final String REJECTED_TX = tx("failed", "rejected_by_issuer", "98000", null);

    // ---- Los pares conocidos (D.4, paso 4) ----

    static Stream<Arguments> knownPairs() {
        return Stream.of(
                Arguments.of("processed", "accredited", APPROVED_TX, Outcome.APPROVED),
                Arguments.of("canceled", "canceled", "", Outcome.CANCELLED),
                Arguments.of("canceled", "expired", "", Outcome.EXPIRED),
                Arguments.of("refunded", "refunded", APPROVED_TX, Outcome.REFUNDED),
                Arguments.of("created", "created", "", Outcome.UNCHANGED),
                Arguments.of("processing", "in_process", "", Outcome.UNCHANGED),
                Arguments.of("processing", "pending_review_manual", "", Outcome.UNCHANGED),
                Arguments.of("action_required", "waiting_retry", REJECTED_TX, Outcome.UNCHANGED),
                Arguments.of("failed", "failed", REJECTED_TX, Outcome.UNCHANGED), // A.20
                Arguments.of("failed", "rejected_by_issuer", REJECTED_TX, Outcome.UNCHANGED), // A.20
                Arguments.of("failed", FIFTY, REJECTED_TX, Outcome.UNCHANGED)); // 50 caracteres caben
    }

    @ParameterizedTest(name = "{0} / {1} da {3}")
    @MethodSource("knownPairs")
    void eachKnownPairGivesItsOutcomeAndKeepsTheValues(String status, String detail, String transactions,
                                                       Outcome expected) {
        GatewayStatus result = translate(order(status, detail, transactions));

        assertThat(result.outcome()).isEqualTo(expected);
        assertThat(result.providerStatus()).isEqualTo(status);
        assertThat(result.providerStatusDetail()).isEqualTo(detail);
        assertThat(result.approvedTransactionsAnomaly()).isFalse();
    }

    // Mercado Pago no envía la clave status_detail en una order recién creada (ADR 0016, H).
    @Test
    void createdWithoutDetailIsUnchangedAndKeepsNoDetail() {
        GatewayStatus result = translate(order("created", null));

        assertThat(result.outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(result.providerStatus()).isEqualTo("created");
        assertThat(result.providerStatusDetail()).isNull();
    }

    @Test
    void createdWithANullDetailIsAlsoUnchanged() {
        GatewayStatus result = translate("{\"id\":\"ORDTST01ABC\",\"status\":\"created\",\"status_detail\":null}");

        assertThat(result.outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(result.providerStatusDetail()).isNull();
    }

    // ---- Lo no reconocido (D.4 y F, punto 1) ----

    static Stream<Arguments> unrecognizedPairs() {
        return Stream.of(
                Arguments.of("processing sin detalle", "processing", null),
                Arguments.of("failed sin detalle", "failed", null),
                Arguments.of("un detalle vacío", "processing", ""),
                Arguments.of("created con un detalle vacío", "created", ""),
                Arguments.of("un detalle de 51 caracteres", "failed", FIFTY + "a"),
                Arguments.of("un detalle con un carácter nulo", "failed", "fail\u0000ed"),
                Arguments.of("un detalle con un \\ud800 suelto", "failed", "x\ud800"),
                Arguments.of("un detalle con mayúsculas", "failed", "Failed"),
                Arguments.of("un detalle con un salto de línea", "failed", "failed\n"),
                Arguments.of("un estado vacío", "", "accredited"),
                Arguments.of("un estado con mayúsculas", "Processed", "accredited"),
                Arguments.of("un estado de 51 caracteres", FIFTY + "a", "x"),
                Arguments.of("waiting_capture (A.14)", "action_required", "waiting_capture"),
                Arguments.of("canceled con otro detalle (P14)", "canceled", "by_admin"),
                Arguments.of("processing con otro detalle (A.2)", "processing", "something_new"),
                Arguments.of("partially_refunded (P14)", "processed", "partially_refunded"),
                Arguments.of("refunded con otro detalle", "refunded", "partially_refunded"),
                Arguments.of("un estado desconocido", "on_hold", "waiting"));
    }

    @ParameterizedTest(name = "{0} da UNRECOGNIZED")
    @MethodSource("unrecognizedPairs")
    void anythingElseIsUnrecognizedAndKeepsWhatArrived(String scenario, String status, String detail) {
        MercadoPagoOrderTranslator.Translation translation = translation(order(status, detail),
                EXPIRY.plusSeconds(3600));

        assertThat(translation.status().outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        // Lo que llegó, completo, para el error operativo: el recorte es solo del log.
        assertThat(translation.status().providerStatus()).isEqualTo(status);
        assertThat(translation.status().providerStatusDetail()).isEqualTo(detail);
        assertThat(translation.problem()).isNotBlank();
    }

    @Test
    void aStatusMissingOrOfAnotherTypeIsUnrecognized() {
        assertThat(translate("{\"id\":\"ORDTST01ABC\"}").outcome()).isEqualTo(Outcome.UNRECOGNIZED);

        GatewayStatus number = translate("{\"id\":\"ORDTST01ABC\",\"status\":5,\"status_detail\":\"x\"}");
        assertThat(number.outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        assertThat(number.providerStatus()).isEqualTo("5");

        GatewayStatus objectDetail = translate(
                "{\"id\":\"ORDTST01ABC\",\"status\":\"created\",\"status_detail\":{\"a\":1}}");
        assertThat(objectDetail.outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        assertThat(objectDetail.providerStatusDetail()).isEqualTo("{\"a\":1}");
    }

    // ---- La marca de A.22 ----

    // La forma de la Order 3 del sandbox: una transacción rechazada (con amount, sin paid_amount) y una aprobada.
    @Test
    void oneProcessedTransactionPayingTheTotalRaisesNoFlag() {
        GatewayStatus result = translate(order("processed", "accredited", REJECTED_TX + "," + APPROVED_TX));

        assertThat(result.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(result.approvedTransactionsAnomaly()).isFalse();
    }

    @Test
    void lessThanTheTotalRaisesNoFlag() {
        GatewayStatus result = translate(order("processed", "accredited",
                tx("processed", "accredited", "98000", "50000")));

        assertThat(result.approvedTransactionsAnomaly()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"\"98000.00\"", "98000", "98000.0", "\"98000.0000\"", "\"0.0001\""})
    void anAmountInTextOrAsANumberIsReadable(String paidAmount) {
        String transaction = "{\"status\":\"processed\",\"status_detail\":\"accredited\",\"paid_amount\":"
                + paidAmount + "}";

        assertThat(translate(order("processed", "accredited", transaction)).approvedTransactionsAnomaly()).isFalse();
    }

    static Stream<Arguments> anomalies() {
        String processed = "{\"status\":\"processed\",\"status_detail\":\"accredited\"";
        return Stream.of(
                Arguments.of("dos transacciones processed", order("processed", "accredited",
                        tx("processed", "accredited", "49000", "49000") + ","
                                + tx("processed", "accredited", "49000", "49000"))),
                Arguments.of("ninguna transacción processed", order("processed", "accredited", REJECTED_TX)),
                Arguments.of("ninguna transacción", order("processed", "accredited", "")),
                Arguments.of("la suma supera el total", order("processed", "accredited",
                        tx("processed", "accredited", "98001", "98001"))),
                Arguments.of("sin paid_amount", order("processed", "accredited",
                        tx("processed", "accredited", "98000", null))),
                Arguments.of("paid_amount ilegible", order("processed", "accredited", processed
                        + ",\"paid_amount\":\"noventa\"}")),
                Arguments.of("paid_amount negativo", order("processed", "accredited", processed
                        + ",\"paid_amount\":\"-1\"}")),
                Arguments.of("paid_amount de otro tipo", order("processed", "accredited", processed
                        + ",\"paid_amount\":true}")),
                // Montos fuera de rango: sin el límite, la suma no terminaría nunca.
                Arguments.of("paid_amount con un exponente enorme en texto", order("processed", "accredited",
                        processed + ",\"paid_amount\":\"1e99999999\"}")),
                Arguments.of("paid_amount con un exponente enorme como número", order("processed", "accredited",
                        processed + ",\"paid_amount\":1e99999999}")),
                Arguments.of("paid_amount con un exponente negativo enorme", order("processed", "accredited",
                        processed + ",\"paid_amount\":\"1e-99999999\"}")),
                Arguments.of("paid_amount con 16 dígitos enteros", order("processed", "accredited",
                        processed + ",\"paid_amount\":\"1000000000000000\"}")),
                Arguments.of("paid_amount con 5 decimales", order("processed", "accredited",
                        processed + ",\"paid_amount\":\"1.00001\"}")),
                Arguments.of("total_amount con un exponente enorme", "{\"id\":\"ORDTST01ABC\",\"status\":\"processed\","
                        + "\"status_detail\":\"accredited\",\"total_amount\":\"1e99999999\","
                        + "\"transactions\":{\"payments\":[" + APPROVED_TX + "]}}"),
                Arguments.of("sin total_amount", "{\"id\":\"ORDTST01ABC\",\"status\":\"processed\","
                        + "\"status_detail\":\"accredited\",\"transactions\":{\"payments\":[" + APPROVED_TX + "]}}"),
                Arguments.of("sin transactions", order("processed", "accredited", null)),
                Arguments.of("transactions con otra forma", "{\"id\":\"ORDTST01ABC\",\"status\":\"processed\","
                        + "\"status_detail\":\"accredited\",\"total_amount\":\"98000\",\"transactions\":[]}"),
                Arguments.of("una transacción que no es un objeto", order("processed", "accredited",
                        APPROVED_TX + ",\"x\"")));
    }

    @ParameterizedTest(name = "{0} enciende la marca")
    @MethodSource("anomalies")
    void theFlagGoesOnButThePaymentIsStillApproved(String scenario, String json) {
        // Ningún caso puede dejar la consulta trabajando sin fin.
        MercadoPagoOrderTranslator.Translation translation =
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> translation(json, EXPIRY));

        assertThat(translation.status().outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(translation.status().approvedTransactionsAnomaly()).isTrue();
        assertThat(translation.problem()).isNotBlank();
    }

    // ---- El vencimiento de A.18 (F, punto 4) ----

    @Test
    void failedExpiredRightAtTheExpiryIsExpired() {
        GatewayStatus result = translation(order("failed", "expired", REJECTED_TX), EXPIRY).status();

        assertThat(result.outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(result.providerStatus()).isEqualTo("failed");
        assertThat(result.providerStatusDetail()).isEqualTo("expired");
    }

    // Un segundo antes, el vencimiento no se cumple según los datos de la order: A.20.
    @Test
    void failedExpiredOneSecondBeforeIsUnchanged() {
        GatewayStatus result = translation(order("failed", "expired", REJECTED_TX), EXPIRY.minusSeconds(1)).status();

        assertThat(result.outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(result.providerStatusDetail()).isEqualTo("expired");
    }

    @Test
    void failedExpiredWithoutTransactionsIsExpired() {
        assertThat(translation(order("failed", "expired", ""), EXPIRY).status().outcome())
                .isEqualTo(Outcome.EXPIRED);
    }

    static Stream<Arguments> expirations() {
        return Stream.of(
                Arguments.of("PT15M", "2026-11-22T10:00:00Z", "2026-11-22T10:15:00Z"),
                Arguments.of("PT24H", "2026-11-22T10:00:00Z", "2026-11-23T10:00:00Z"),
                Arguments.of("P1D", "2026-11-22T10:00:00Z", "2026-11-23T10:00:00Z"),
                // Una fecha con la zona de Colombia: las 05:00 en -05:00 son las 10:00 UTC.
                Arguments.of("PT15M", "2026-11-22T05:00:00-05:00", "2026-11-22T10:15:00Z"));
    }

    @ParameterizedTest(name = "{1} + {0} vence a las {2}")
    @MethodSource("expirations")
    void theExpiryComesFromTheOrderData(String expiration, String created, String expiry) {
        String json = "{\"id\":\"ORDTST01ABC\",\"status\":\"failed\",\"status_detail\":\"expired\","
                + "\"created_date\":\"" + created + "\",\"expiration_time\":\"" + expiration + "\","
                + "\"transactions\":{\"payments\":[" + REJECTED_TX + "]}}";
        Instant at = Instant.parse(expiry);

        assertThat(translation(json, at).status().outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(translation(json, at.minusSeconds(1)).status().outcome()).isEqualTo(Outcome.UNCHANGED);
    }

    static Stream<Arguments> unreadableDates() {
        String start = "{\"id\":\"ORDTST01ABC\",\"status\":\"failed\",\"status_detail\":\"expired\","
                + "\"transactions\":{\"payments\":[" + REJECTED_TX + "]}";
        return Stream.of(
                Arguments.of("sin created_date", start + ",\"expiration_time\":\"PT15M\"}"),
                Arguments.of("sin expiration_time", start + ",\"created_date\":\"" + CREATED + "\"}"),
                Arguments.of("created_date ilegible", start + ",\"created_date\":\"ayer\",\"expiration_time\":\"PT15M\"}"),
                Arguments.of("created_date sin zona", start
                        + ",\"created_date\":\"2026-11-22T10:00:00\",\"expiration_time\":\"PT15M\"}"),
                Arguments.of("created_date de otro tipo", start
                        + ",\"created_date\":1763805600,\"expiration_time\":\"PT15M\"}"),
                Arguments.of("expiration_time ilegible", start
                        + ",\"created_date\":\"" + CREATED + "\",\"expiration_time\":\"15 minutos\"}"),
                Arguments.of("expiration_time en meses", start
                        + ",\"created_date\":\"" + CREATED + "\",\"expiration_time\":\"P1M\"}"),
                Arguments.of("expiration_time cero", start
                        + ",\"created_date\":\"" + CREATED + "\",\"expiration_time\":\"PT0S\"}"),
                Arguments.of("expiration_time negativo", start
                        + ",\"created_date\":\"" + CREATED + "\",\"expiration_time\":\"PT-1M\"}"));
    }

    // No saber no es lo mismo que "no venció": no reconocido, no A.20.
    @ParameterizedTest(name = "{0} da UNRECOGNIZED")
    @MethodSource("unreadableDates")
    void failedExpiredWithUnreadableDatesIsUnrecognized(String scenario, String json) {
        MercadoPagoOrderTranslator.Translation translation = translation(json, EXPIRY.plusSeconds(86_400 * 40));

        assertThat(translation.status().outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        assertThat(translation.status().providerStatus()).isEqualTo("failed");
        assertThat(translation.status().providerStatusDetail()).isEqualTo("expired");
        assertThat(translation.problem()).isNotBlank();
    }

    static Stream<Arguments> transactionsThatDoNotClose() {
        return Stream.of(
                Arguments.of("una aprobada", REJECTED_TX + "," + APPROVED_TX),
                Arguments.of("una en proceso", tx("processing", "in_process", "98000", null)),
                Arguments.of("una con un valor no reconocido", tx("weird", "x", "98000", null)),
                Arguments.of("una sin estado", "{\"amount\":\"98000\"}"),
                Arguments.of("una que no es un objeto", "\"x\""));
    }

    // A.18, condición 3: si una transacción no es failed, es un caso no reconocido, aunque ya haya vencido.
    @ParameterizedTest(name = "failed / expired con {0} da UNRECOGNIZED")
    @MethodSource("transactionsThatDoNotClose")
    void failedExpiredWithATransactionThatIsNotFailedIsUnrecognized(String scenario, String transactions) {
        assertThat(translation(order("failed", "expired", transactions), EXPIRY).status().outcome())
                .isEqualTo(Outcome.UNRECOGNIZED);
    }

    @Test
    void failedExpiredWithTransactionsMissingIsUnrecognized() {
        assertThat(translation(order("failed", "expired", null), EXPIRY).status().outcome())
                .isEqualTo(Outcome.UNRECOGNIZED);
    }
}
