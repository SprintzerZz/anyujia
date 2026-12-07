package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.boxim.legal.core.service.LegalQueryRouter.RouteType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LegalQueryRouterTest {
    private final LegalQueryRouter router = new LegalQueryRouter();

    @ParameterizedTest
    @CsvSource({
            "民法典第710条怎么规定的, ARTICLE_LOOKUP",
            "第七百三十条是什么意思, ARTICLE_LOOKUP",
            "合同约定违反民法典第七百二十二条吗, ARTICLE_LOOKUP",
            "合同第5条说押金不退合理吗, CONTRACT_CLAUSE",
            "我签的这份合同里违约金条款有问题吗, CONTRACT_CLAUSE",
            "房东能随时开门进来检查吗, GENERAL",
            "那我应该怎么办, GENERAL",
            "帮我写周报, OUT_OF_SCOPE",
            "公司拖欠工资怎么办, OUT_OF_SCOPE",
            "房东说押金抵工资可以吗, GENERAL",
            "民法典七百三十四条能给我看看吗, ARTICLE_LOOKUP",
            "帮我写一首赞美房东的诗, OUT_OF_SCOPE",
            "房东推荐的股票值不值得买, OUT_OF_SCOPE",
            "劳动合同到期公司不续签怎么赔, OUT_OF_SCOPE",
            "这份租房合同里押金条款合理吗, CONTRACT_CLAUSE"
    })
    void routesByConservativeRules(String query, RouteType expected) {
        assertThat(router.route(query).type()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"押金能否扣除？, true", "公司拖欠工资应该怎么办？, false", "民法典第710条, false",
            "租来的房子被卖了我就得走吗？, true", "中介额外收没标出来的费用可以吗？, true",
            "离婚房子怎么分？, false", "帮我写一首赞美房东的诗, false"})
    void keepsTheStrictScopeCheckForStandaloneQuestions(String query, boolean expected) {
        assertThat(router.isRentalQuestion(query)).isEqualTo(expected);
    }
}
