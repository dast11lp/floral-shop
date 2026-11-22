package com.floralshop.backend.payment.application.port.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.floralshop.backend.payment.application.port.out.CancelResult.Outcome;

// Los datos de la cancelación de un cobro (ADR 0016, F, "El adaptador de la pasarela", puntos 3 y 5). Java puro.
class CancelRequestAndResultTest {

    private static final String ORDER = "3f1c2a7e-8b4d-4e21-9a55-0c6f1d2e3b4a";

    @Test
    void aRequestNeedsTheChargeTheOrderAndThePayment() {
        CancelRequest request = new CancelRequest("ORDTST01ABC", ORDER, 7L);

        assertThat(request.providerReference()).isEqualTo("ORDTST01ABC");
        assertThat(request.orderPublicCode()).isEqualTo(ORDER);
        assertThat(request.paymentId()).isEqualTo(7L);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void aRequestWithoutChargeReferenceIsAnError(String reference) {
        assertThatThrownBy(() -> new CancelRequest(reference, ORDER, 7L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // El código del pedido va en la llave, que viaja en un encabezado HTTP: nada que pueda romperlo.
    @ParameterizedTest(name = "el código \"{0}\" no se acepta")
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "abc\ndef", "abc\r\nX-Otro: 1", "abc def", "pedido_1", "pedido:1", "pedidó",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}) // 65 caracteres
    void aRequestWithAnInvalidOrderCodeIsAnError(String orderCode) {
        assertThatThrownBy(() -> new CancelRequest("ORDTST01ABC", orderCode, 7L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anOrderCodeOfSixtyFourCharactersFits() {
        assertThat(new CancelRequest("ORDTST01ABC", "a".repeat(64), 7L).orderPublicCode()).hasSize(64);
    }

    @Test
    void aRequestWithoutPaymentIsAnError() {
        assertThatThrownBy(() -> new CancelRequest("ORDTST01ABC", ORDER, null))
                .isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void aRequestWithANonPositivePaymentIsAnError(long paymentId) {
        assertThatThrownBy(() -> new CancelRequest("ORDTST01ABC", ORDER, paymentId))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Solo CANCELLED confirma; con lo demás, quien necesite saber vuelve a consultar.
    @ParameterizedTest
    @EnumSource(Outcome.class)
    void onlyCancelledConfirms(Outcome outcome) {
        CancelResult result = new CancelResult(outcome, "cancel-x", 200, List.of());

        assertThat(result.confirmed()).isEqualTo(outcome == Outcome.CANCELLED);
    }

    @Test
    void withoutAnswerThereIsNoHttpStatusAndNoCodes() {
        CancelResult result = new CancelResult(Outcome.UNCONFIRMED, "cancel-x", null, null);

        assertThat(result.httpStatus()).isNull();
        assertThat(result.errorCodes()).isEmpty();
    }

    @Test
    void theCodesCannotBeChangedAfterwards() {
        List<String> codes = new ArrayList<>(List.of("resource_locked"));
        CancelResult result = new CancelResult(Outcome.UNCONFIRMED, "cancel-x", 423, codes);
        codes.add("other");

        assertThat(result.errorCodes()).containsExactly("resource_locked");
        assertThatThrownBy(() -> result.errorCodes().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void theOutcomeAndTheKeyAreRequired() {
        assertThatThrownBy(() -> new CancelResult(null, "cancel-x", 200, List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CancelResult(Outcome.CANCELLED, null, 200, List.of()))
                .isInstanceOf(NullPointerException.class);
    }
}
