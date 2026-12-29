package org.identigon.effigies;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.function.Consumer;

/**
 * Reads the text of {@code IDENTIGON_SALT} (SPEC §4). No message ever contains any of that text.
 */
final class SaltValue {

  static final String HOW_TO_CREATE =
      "Create a salt with `openssl rand -hex 32` and write \"hex:\" before the result.";

  private static final String HEX = "hex:";
  private static final String BASE64 = "base64:";
  private static final String PASSPHRASE = "passphrase:";

  private SaltValue() {}

  /** A salt that cannot be used, with a message for the user that never quotes it. */
  static final class InvalidSaltException extends Exception {
    private static final long serialVersionUID = 1L;

    InvalidSaltException(String message) {
      super(message);
    }
  }

  /**
   * Returns the salt bytes that {@code text} stands for.
   *
   * @throws InvalidSaltException if the text after a prefix is not in that encoding, or the prefix
   *     is reserved
   */
  static byte[] parse(String text, Consumer<String> warnings) throws InvalidSaltException {
    if (hasPrefix(text, HEX)) {
      try {
        return HexFormat.of().parseHex(text.substring(HEX.length()));
      } catch (IllegalArgumentException _) {
        // The cause quotes the text, so it is dropped.
        throw new InvalidSaltException(
            "IDENTIGON_SALT starts with \"hex:\" but the rest is not pairs of hexadecimal digits.");
      }
    }
    if (hasPrefix(text, BASE64)) {
      try {
        return Base64.getDecoder().decode(text.substring(BASE64.length()));
      } catch (IllegalArgumentException _) {
        throw new InvalidSaltException(
            "IDENTIGON_SALT starts with \"base64:\" but the rest is not valid base64.");
      }
    }
    if (hasPrefix(text, PASSPHRASE)) {
      throw new InvalidSaltException(
          "IDENTIGON_SALT cannot start with \"passphrase:\", which is reserved. " + HOW_TO_CREATE);
    }
    warnings.accept(
        "IDENTIGON_SALT is plain text. Unless it is long and random, someone with the copy could"
            + " find it by trial, and then test guesses of the real values. "
            + HOW_TO_CREATE
            + " Any change to the salt, including adding a prefix, changes the values generated.");
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static boolean hasPrefix(String text, String prefix) {
    return text.regionMatches(true, 0, prefix, 0, prefix.length());
  }
}
