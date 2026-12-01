package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Base64;

/**
 * Dependency-free codec using Java serialization (Base64 encoded). Blackboards and task values
 * must be {@link java.io.Serializable}. Meant for tests and single-JVM setups; use the JSON codec
 * from {@code jabet-jackson} for databases.
 */
public final class JavaSerializationCodec implements JabetCodec {

  @Override
  public String encodeState(TreeState state) {
    return encode(state);
  }

  @Override
  public TreeState decodeState(String encoded) {
    return (TreeState) decode(encoded);
  }

  @Override
  public String encodeBlackboard(Object blackboard) {
    return encode(blackboard);
  }

  @Override
  public <BB> BB decodeBlackboard(String encoded, Class<BB> type) {
    return type.cast(decode(encoded));
  }

  @Override
  public String encodeValue(Object value) {
    return encode(value);
  }

  @Override
  public Object decodeValue(String encoded) {
    return decode(encoded);
  }

  private static String encode(Object value) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    } catch (IOException e) {
      throw new JabetException("cannot serialize " + value.getClass().getName(), e);
    }
    return Base64.getEncoder().encodeToString(bytes.toByteArray());
  }

  private static Object decode(String encoded) {
    byte[] bytes = Base64.getDecoder().decode(encoded);
    try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
      return in.readObject();
    } catch (IOException | ClassNotFoundException e) {
      throw new JabetException("cannot deserialize value", e);
    }
  }
}
