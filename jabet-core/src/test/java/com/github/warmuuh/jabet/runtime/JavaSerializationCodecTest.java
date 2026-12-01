package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.support.AbstractCodecTest;

class JavaSerializationCodecTest extends AbstractCodecTest {

  @Override
  protected JabetCodec createCodec() {
    return new JavaSerializationCodec();
  }
}
