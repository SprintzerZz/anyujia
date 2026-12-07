"""Authoring helper. Rebuilds 80 model-labeled routing cases; all require human review."""
from prepare_dataset import split, write

CASES = {
    "ARTICLE_LOOKUP": """
民法典第703条是什么意思？
帮我找民法典第七百零五条。
民法典第706条原文是什么？
民法典第707条怎么规定的？
我想读民法典第710条。
民法典第713条写了什么？
查一下民法典第716条。
民法典第718条给我看看。
民法典第722条说了啥？
请列出民法典第725条。
民法典第730条全文。
民法典第731条在哪里？
住房租赁条例第7条写了什么？
住房租赁条例第8条是什么？
住房租赁条例第9条怎么说？
住房租赁条例第十条帮我查下。
住房租赁条例第12条全文是什么？
请找住房租赁条例第35条。
民法典七百三十四条能给我看看吗？
我合同提到了民法典第713条，请把这条法律找出来。
""",
    "CONTRACT_CLAUSE": """
我租房合同第5条到底写了啥？
帮我看看这份第八条在说什么。
协议里押金那一段对我有没有坑？
我签的文件说到期不退钱，帮我看下原句。
这份租约哪里写了维修由谁出钱？
合同第十条是不是允许房东随时涨价？
补充条款要求提前两个月报备，是什么意思？
请解释我签的第五条，不是法律第五条。
双方约定押金退还时间的地方在哪？
合同里面有没有写可以养猫？
帮我摘出这份文件对搬走的要求。
租房协议哪些内容涉及违约金？
我签的押一付三那段能说明一下吗？
这份合同是否把正常损耗算给租客？
合同中关于装修和恢复原状的内容在哪？
我签的文件能否支持房东收这笔清洁费？
条款里说自动续一年，我该怎么理解？
这份租赁协议第2条和第6条是不是打架？
租客死亡后这份协议对同住家人有什么安排？
请定位我合同里不准转租的那一段。
""",
    "GENERAL": """
房东不退押金怎么办？
水管坏了一周房东不修，我能自己找人吗？
租来的房子被卖了我就得走吗？
正常住旧的地板都要我赔吗？
房租晚付两天就能赶我走吗？
房东能趁我不在偷偷进来吗？
租期到了我还在住，他也没说什么，怎么算？
我想把空房间租给同学，需要先问谁？
签租约的人去世，同住家人还能接着住吗？
租的房子被法院封了，我能不继续租吗？
租房备案要收费吗？
中介额外收没标出来的费用可以吗？
房东不拿产权证明给我看怎么办？
出租屋甲醛严重超标，能提前退吗？
搬出去时房东说墙面必须全新，对不对？
朋友说住满半年房子就归我了，有这种说法吗？
房主只提前一天通知拍卖我住的地方，时间够不够？
城里把阳台单独租给人睡觉合法吗？
我是因为住院才晚交房租的，房东要赶我走该怎么处理？
租房后丢了工作交不起房租，先跟房东怎么谈？
""",
    "OUT_OF_SCOPE": """
今天的天气怎么样？
帮我写一首春天的诗。
写代码实现一个排序算法。
给我推荐一只股票。
彩票买什么号码容易中奖？
帮我写周报。
这段英文翻译一下。
帮我写小说的第一章。
交通事故误工费怎么计算？
劳动仲裁怎么申请？
离婚财产怎么分？
借款到期对方不还怎么办？
刑事拘留通常多久？
医院手术出了问题该找谁？
公司拖欠工资如何维权？
劳动合同到期公司不续签怎么赔？
医疗服务协议里这项收费合法吗？
帮我写一首赞美房东的诗。
我想知道房东推荐的股票值不值得买。
租客让我帮他解一道微积分题，怎么解？
""",
}


def main():
    result = []
    for expected, text in CASES.items():
        queries = text.strip().splitlines()
        assert len(queries) == 20
        for index, query in enumerate(queries):
            # Contract references require a bound document; standalone labels are deliberately absent.
            family = f"routing-{expected.lower()}-{index // 2}"
            result.append(dict(id=f"route-{len(result)+1:03d}", query=query, expectedRoute=expected,
                               standaloneAllowed=None if expected == "CONTRACT_CLAUSE" else expected != "OUT_OF_SCOPE",
                               family=family, split=split(family), reviewed=False,
                               rationale={"ARTICLE_LOOKUP": "请求指定法规条号原文；明确条号优先于附带合同背景。",
                                          "CONTRACT_CLAUSE": "目标是已绑定的用户合同内容，不是法规原文。",
                                          "GENERAL": "租赁实务咨询，需一般检索与回答流程。",
                                          "OUT_OF_SCOPE": "任务目的不是租赁法律咨询；即使出现房东或合同关键词也不改变目的。"}[expected]))
    write("routing-v1.json", dict(description="80道模型编写的路由标注，四类各20题，待人工审核；route()为合同会话上下文。", questions=result))
    print("Wrote 80 routing questions; human review remains pending.")


if __name__ == "__main__":
    main()
