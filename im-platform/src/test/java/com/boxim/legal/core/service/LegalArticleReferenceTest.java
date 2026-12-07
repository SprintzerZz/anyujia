package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LegalArticleReferenceTest {
    @ParameterizedTest
    @CsvSource({"1,一", "10,十", "12,十二", "20,二十", "105,一百零五", "110,一百一十", "703,七百零三",
            "710,七百一十", "1000,一千", "1005,一千零五", "1050,一千零五十", "1260,一千二百六十"})
    void writesStatuteStyleChineseNumerals(int number, String expected) {
        assertThat(LegalArticleReference.toChinese(number)).isEqualTo(expected);
        assertThat(LegalArticleReference.parseNumber(expected)).isEqualTo(number);
    }

    @Test
    void extractsArabicAndChineseArticleReferencesFromQuery() {
        assertThat(LegalArticleReference.extract("民法典第710条和第 七百三十 条有什么区别，第两百条呢"))
                .containsExactly(710, 730, 200);
        assertThat(LegalArticleReference.extract("押金什么时候退")).isEmpty();
        assertThat(LegalArticleReference.extract("民法典七百二十五条说了什么")).containsExactly(725);
        assertThat(LegalArticleReference.extract("住房租赁条例12条")).containsExactly(12);
        assertThat(LegalArticleReference.extract("这三条要求合理吗")).isEmpty();
    }

    @Test
    void readsStoredLabelsAndProducesBothSpellings() {
        assertThat(LegalArticleReference.numberOf("第七百一十条")).isEqualTo(710);
        assertThat(LegalArticleReference.numberOf("第十四章 租赁合同")).isNull();
        assertThat(LegalArticleReference.labels(710)).containsExactly("第七百一十条", "第710条");
    }
}
