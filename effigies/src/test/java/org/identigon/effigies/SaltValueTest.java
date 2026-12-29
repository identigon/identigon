package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SaltValueTest {

  private static final byte[] BYTES = {0, 1, 2, (byte) 0xfd, (byte) 0xfe, (byte) 0xff};

  private final List<String> warnings = new ArrayList<>();

  @Test
  void encodedValuesAreDecodedWithoutAWarning() throws Exception {
    for (String text :
        List.of("hex:000102fdfeff", "HEX:000102FDFEFF", "base64:AAEC/f7/", "Base64:AAEC/f7/")) {
      assertArrayEquals(BYTES, SaltValue.parse(text, warnings::add), text);
    }
    assertTrue(warnings.isEmpty(), warnings.toString());
  }

  /** Existing salts must go on giving the same output, so these bytes must never change. */
  @Test
  void plainTextKeepsItsUtf8BytesAndIsWarnedAbout() throws Exception {
    String text = "correct horse battery \u00e9";

    assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), SaltValue.parse(text, warnings::add));
    assertEquals(1, warnings.size());
    assertTrue(warnings.getFirst().contains("openssl rand -hex 32"), warnings.getFirst());
    assertFalse(warnings.getFirst().contains("horse"), warnings.getFirst());
  }

  /** Hexadecimal digits with no prefix were always plain text, and still are. */
  @Test
  void hexadecimalDigitsWithoutThePrefixAreStillPlainText() throws Exception {
    String text = "000102fdfeff000102fdfeff";

    assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), SaltValue.parse(text, warnings::add));
  }

  @Test
  void badEncodingsAndTheReservedPrefixAreRefusedWithoutQuotingTheValue() {
    for (String text :
        List.of("hex:secretsecret", "hex:abc", "base64:secret!!", "passphrase:secret words")) {
      SaltValue.InvalidSaltException refused =
          assertThrows(
              SaltValue.InvalidSaltException.class,
              () -> SaltValue.parse(text, warnings::add),
              text);

      String rest = text.substring(text.indexOf(':') + 1);
      assertFalse(refused.getMessage().contains(rest), refused.getMessage());
      assertNull(refused.getCause());
    }
    assertTrue(warnings.isEmpty(), warnings.toString());
  }
}
