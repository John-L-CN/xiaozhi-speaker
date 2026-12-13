package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OnlineTransducerModelConfig}（流式 zipformer/transducer 三件套）。 */
public class OnlineTransducerModelConfig {
    public String encoder = "";
    public String decoder = "";
    public String joiner = "";
    public QnnConfig qnnConfig = new QnnConfig();

    public OnlineTransducerModelConfig() {
    }

    public OnlineTransducerModelConfig(String encoder, String decoder, String joiner) {
        this.encoder = encoder;
        this.decoder = decoder;
        this.joiner = joiner;
    }
}
