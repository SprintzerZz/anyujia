package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.domain.entity.LegalSource;
import com.boxim.legal.core.domain.entity.LegalSourceChunk;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HybridLegalRankerTest {
    @Test
    void fusesLexicalVectorAndLegalIntentThenReranksAuthoritativeEvidence() {
        LegalAiProperties properties = new LegalAiProperties();
        HybridLegalRanker ranker = new HybridLegalRanker(properties);
        LegalSource official = source(1L, "住房租赁条例", "国务院", "https://www.gov.cn/law");
        LegalSource blog = source(2L, "租房博客", null, "https://example.com/post");
        LegalSourceChunk officialDeposit = chunk(11L, 1L, "第二十条",
                "出租人收取押金的，应当约定押金返还时间和扣除情形。");
        LegalSourceChunk vectorOnly = chunk(12L, 2L, null, "居住期间应保持房间整洁。");
        LegalSourceChunk unrelated = chunk(13L, 2L, null, "租赁房屋维修责任由双方约定。");

        var result = ranker.rank("押金什么时候退还", Map.of(1L, official, 2L, blog),
                List.of(vectorOnly, unrelated, officialDeposit),
                Map.of(11L, 0.97D, 12L, 1.0D, 13L, 0.0D), 3);

        assertThat(result).extracting(passage -> passage.chunkId())
                .startsWith(11L)
                .contains(12L);
        assertThat(result.get(0).articleNumber()).isEqualTo("第二十条");
    }

    @Test
    void fallsBackToIntentAndLexicalChannelsWithoutQueryVector() {
        LegalAiProperties properties = new LegalAiProperties();
        HybridLegalRanker ranker = new HybridLegalRanker(properties);
        LegalSource source = source(1L, "民法典", "全国人民代表大会", "https://www.gov.cn/law");
        LegalSourceChunk deposit = chunk(11L, 1L, "第七百零三条", "保证金扣除应当具有合同依据。");

        var result = ranker.rank("押金被没收", Map.of(1L, source), List.of(deposit), Map.of(), 1);

        assertThat(result).singleElement().satisfies(passage -> {
            assertThat(passage.chunkId()).isEqualTo(11L);
            assertThat(passage.score()).isPositive();
        });
    }

    @Test
    void bridgesColloquialRentalLanguageToStatutoryTerms() {
        LegalAiProperties properties = new LegalAiProperties();
        HybridLegalRanker ranker = new HybridLegalRanker(properties);
        LegalSource source = source(1L, "住房租赁条例", "国务院", "https://www.gov.cn/law");
        LegalSourceChunk entryRule = chunk(11L, 1L, "第九条",
                "出租人不得擅自进入租赁住房，但是经承租人同意或者依法可以进入的除外。");
        LegalSourceChunk unrelated = chunk(12L, 1L, "第三十条", "住房租赁企业应当建立内部管理制度。");

        var result = ranker.rank("房东能随时自己开门进来检查房屋吗", Map.of(1L, source),
                List.of(unrelated, entryRule), Map.of(), 2);

        assertThat(result).extracting(passage -> passage.chunkId()).startsWith(11L);
    }

    @Test
    void ranksExplicitlyRequestedArticleFirstEvenWhenWrittenInArabicNumerals() {
        LegalAiProperties properties = new LegalAiProperties();
        HybridLegalRanker ranker = new HybridLegalRanker(properties);
        LegalSource civilCode = source(1L, "中华人民共和国民法典", "全国人民代表大会", "https://www.gov.cn/law");
        LegalSource regulation = source(2L, "住房租赁条例", "国务院", "https://www.gov.cn/rule");
        LegalSourceChunk target = chunk(11L, 1L, "第七百一十条",
                "承租人按照约定的方法或者根据租赁物的性质使用租赁物，致使租赁物受到损耗的，不承担赔偿责任。");
        LegalSourceChunk sameNumberOtherLaw = chunk(12L, 2L, "第七百一十条", "住房租赁企业应当依法经营。");
        LegalSourceChunk lexicalDecoy = chunk(13L, 1L, "第七百一十一条",
                "承租人未按照约定的方法使用租赁物，致使租赁物受到损失的，出租人可以解除合同并请求赔偿损失。");

        var result = ranker.rank("民法典第710条怎么规定的租赁物损耗", Map.of(1L, civilCode, 2L, regulation),
                List.of(lexicalDecoy, sameNumberOtherLaw, target), Map.of(), 3);

        assertThat(result.get(0).chunkId()).isEqualTo(11L);
        assertThat(result.get(1).chunkId()).isNotEqualTo(12L);
    }

    private LegalSource source(Long id, String title, String issuer, String url) {        LegalSource source = new LegalSource();
        source.setId(id);
        source.setTitle(title);
        source.setIssuer(issuer);
        source.setSourceUrl(url);
        source.setEffectiveFrom(LocalDate.of(2025, 1, 1));
        return source;
    }

    private LegalSourceChunk chunk(Long id, Long sourceId, String article, String text) {
        LegalSourceChunk chunk = new LegalSourceChunk();
        chunk.setId(id);
        chunk.setSourceId(sourceId);
        chunk.setArticleNumber(article);
        chunk.setChunkText(text);
        return chunk;
    }
}
