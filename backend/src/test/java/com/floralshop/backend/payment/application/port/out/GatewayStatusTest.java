package com.floralshop.backend.payment.application.port.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;

// La segunda garantía del formato de los valores del proveedor (ADR 0016, F, "El adaptador de la pasarela",
// punto 1). Java puro.
class GatewayStatusTest {

    private static final String FIFTY = "a".repeat(50);

    @Test
    void aKnownOutcomeKeepsTheProviderValues() {
        GatewayStatus status = GatewayStatus.of(Outcome.APPROVED, "processed", "accredited");

        assertThat(status.providerStatus()).isEqualTo("processed");
        assertThat(status.providerStatusDetail()).isEqualTo("accredited");
        assertThat(status.approvedTransactionsAnomaly()).isFalse();
    }

    // Mercado Pago no envía el detalle de una order recién creada (ADR 0016, H).
    @Test
    void aKnownOutcomeAcceptsAMissingDetail() {
        assertThat(GatewayStatus.of(Outcome.UNCHANGED, "created", null).providerStatusDetail()).isNull();
    }

    @Test
    void fiftyCharactersFitTheColumns() {
        assertThat(GatewayStatus.of(Outcome.UNCHANGED, "failed", FIFTY).providerStatusDetail()).hasSize(50);
    }

    @ParameterizedTest(name = "el estado \"{0}\" no se acepta")
    @ValueSource(strings = {"", "Processed", "processed ", "pro-cessed", "processed\n", "processed\u0000", "\ud800",
            "procesado_á"})
    void aKnownOutcomeRejectsAStatusOutOfFormat(String status) {
        assertThatThrownBy(() -> GatewayStatus.of(Outcome.APPROVED, status, "accredited"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKnownOutcomeRejectsAMissingStatus() {
        assertThatThrownBy(() -> GatewayStatus.of(Outcome.UNCHANGED, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "el detalle \"{0}\" no se acepta")
    @ValueSource(strings = {"", "Accredited", "accredited\n", "accredited\u0000", "\ud800"})
    void aKnownOutcomeRejectsADetailOutOfFormat(String detail) {
        assertThatThrownBy(() -> GatewayStatus.of(Outcome.APPROVED, "processed", detail))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKnownOutcomeRejectsMoreThanFiftyCharacters() {
        assertThatThrownBy(() -> GatewayStatus.of(Outcome.UNCHANGED, "failed", FIFTY + "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GatewayStatus.of(Outcome.UNCHANGED, FIFTY + "a", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Lo no reconocido llega tal cual, para el error operativo; nunca se guarda (D.4).
    @Test
    void unrecognizedKeepsWhateverArrived() {
        GatewayStatus status = GatewayStatus.unrecognized("Weird\u0000" + FIFTY, null);

        assertThat(status.outcome()).isEqualTo(Outcome.UNRECOGNIZED);
        assertThat(status.providerStatus()).isEqualTo("Weird\u0000" + FIFTY);
        assertThat(GatewayStatus.unrecognized(null, null).providerStatus()).isNull();
    }

    @Test
    void theAnomalyFlagGoesOnlyWithApproved() {
        assertThat(new GatewayStatus(Outcome.APPROVED, "processed", "accredited", true)
                .approvedTransactionsAnomaly()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = "APPROVED", mode = EnumSource.Mode.EXCLUDE)
    void theAnomalyFlagIsRejectedWithAnyOtherOutcome(Outcome outcome) {
        assertThatThrownBy(() -> new GatewayStatus(outcome, "canceled", "canceled", true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theOutcomeIsRequired() {
        assertThatThrownBy(() -> GatewayStatus.of(null, "processed", "accredited"))
                .isInstanceOf(NullPointerException.class);
    }
}
