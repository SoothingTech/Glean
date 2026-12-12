package com.soothingtech.glean.ingest.gateway;

import com.soothingtech.glean.ingest.config.IngestProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AppSecret 落库加密（纯单测：不发网络、不连数据库）。
 */
class QqOfficialSecretCipherTest {

    private static QqOfficialSecretCipher cipherWithKey(String aesKey) {
        IngestProperties properties = new IngestProperties();
        properties.getStorage().setAesKey(aesKey);
        return new QqOfficialSecretCipher(properties);
    }

    @Test
    void roundTripsSecret() {
        QqOfficialSecretCipher cipher = cipherWithKey("glean-dev-aes-gcm-key-32-bytes!!");
        String secret = "AbCdEf0123456789-SECRET";

        String stored = cipher.encrypt(secret);

        assertThat(stored).doesNotContain(secret);
        assertThat(cipher.decrypt(stored)).isEqualTo(secret);
    }

    @Test
    void sameSecretProducesDifferentCiphertext() {
        QqOfficialSecretCipher cipher = cipherWithKey("glean-dev-aes-gcm-key-32-bytes!!");
        String secret = "same-secret";

        assertThat(cipher.encrypt(secret)).isNotEqualTo(cipher.encrypt(secret));
    }

    @Test
    void decryptFailsWithAnotherKey() {
        QqOfficialSecretCipher writer = cipherWithKey("glean-dev-aes-gcm-key-32-bytes!!");
        QqOfficialSecretCipher reader = cipherWithKey("another-key-for-decryption-test-32b");

        String stored = writer.encrypt("secret-value");

        assertThatThrownBy(() -> reader.decrypt(stored))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hintOnlyExposesLastFourChars() {
        assertThat(QqOfficialSecretCipher.hint("AbCdEf0123456789")).isEqualTo("****6789");
        assertThat(QqOfficialSecretCipher.hint("abc")).isEqualTo("****");
        assertThat(QqOfficialSecretCipher.hint(null)).isEqualTo("****");
    }
}
