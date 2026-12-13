package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OfflineTransducerModelConfig}（zipformer/transducer 三件套）。 */
public class OfflineTransducerModelConfig {
    public String encoder = "";
    public String decoder = "";
    public String joiner = "";
    public QnnConfig qnnConfig = new QnnConfig();

    public OfflineTransducerModelConfig() {
    }

    public OfflineTransducerModelConfig(String encoder, String decoder, String joiner) {
        this.encoder = encoder;
        this.decoder = decoder;
        this.joiner = joiner;
    }
}
