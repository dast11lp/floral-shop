package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

// Cómo se escribe en el log un texto de Mercado Pago: recortado y escapado (ADR 0016, F, punto 1). Java puro.
class LogSafeTest {

    @Test
    void aShortPrintableTextIsUnchanged() {
        assertThat(LogSafe.text("action_required waiting_capture")).isEqualTo("action_required waiting_capture");
    }

    @Test
    void aMissingValueSaysSo() {
        assertThat(LogSafe.text(null)).isEqualTo("(sin valor)");
    }

    @Test
    void controlAndNonAsciiCharactersAreEscaped() {
        assertThat(LogSafe.text("a\nb\r\tc")).isEqualTo("a\\nb\\r\\tc");
        assertThat(LogSafe.text("x\u0000y")).isEqualTo("x\\u0000y");
        assertThat(LogSafe.text("\ud800")).isEqualTo("\\ud800");
        assertThat(LogSafe.text("café")).isEqualTo("caf\\u00e9");
        assertThat(LogSafe.text("\u007f")).isEqualTo("\\u007f");
    }

    // Si no se duplicara, un "\n" literal de Mercado Pago se vería igual que un salto de línea escapado.
    @Test
    void aBackslashIsDoubled() {
        assertThat(LogSafe.text("a\\nb")).isEqualTo("a\\\\nb");
    }

    @Test
    void exactlyTwoHundredCharactersAreNotClipped() {
        String value = "a".repeat(200);

        assertThat(LogSafe.text(value)).isEqualTo(value);
    }

    @Test
    void aLongTextIsClippedWithItsRealLength() {
        String value = "a".repeat(10_000);

        assertThat(LogSafe.text(value))
                .isEqualTo("a".repeat(200) + "... (recortado; largo real: 10000 caracteres)");
        // El original no cambia: el recorte es solo para el log.
        assertThat(value).hasSize(10_000);
    }

    @Test
    void theClipIsDoneBeforeEscaping() {
        String value = "\n".repeat(300);

        assertThat(LogSafe.text(value)).isEqualTo("\\n".repeat(200) + "... (recortado; largo real: 300 caracteres)");
    }

    @Test
    void eachCodeIsEscaped() {
        assertThat(LogSafe.texts(Arrays.asList("resource_locked", null, "x\ny")))
                .isEqualTo(List.of("resource_locked", "(sin valor)", "x\\ny"));
    }
}
