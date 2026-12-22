"""Opt-in paired synthetic short-question experiment. No production data or held-out records."""
import argparse
import json
import math
import os
from pathlib import Path

CASES = [
    ("为什么要锁库存", "下单预占可售数量，避免并发购买引发超卖。"),
    ("冷静期是什么", "预售订单付款后可在观察期内无理由撤销，仓库暂缓发运。"),
    ("什么是逆向物流", "退换货时商品由消费者送回商家仓库的运输过程。"),
    ("为什么会拆包", "货品分布在不同仓库时，系统按发货仓拆分为多个包裹。"),
    ("价保机制是什么", "购买后在保障期内商品降价，可申请退回差额。"),
    ("为什么要做幂等", "支付回调可能重复到达，按交易流水去重可以避免多次入账。"),
]
DISTRACTORS = [
    "冻结账户需要双人复核。", "库存盘点由库管每周执行。", "异常支付由客服处理。",
    "物流轨迹每天同步。", "保修期自签收日开始。", "发票按月汇总。",
    "仓库按温度分区存放食品。", "促销价格由运营审核。", "包装破损可申请补发。",
    "重复优惠券不可同时使用。", "取消订阅后下月生效。", "订单可以合并开票。",
]


def fuse(dense, hyde=None):
    # Vector-only isolation experiment, using the application's short-query vector and HyDE weights.
    scores = {doc: .35 / (60 + rank) for rank, doc in enumerate(dense, 1)}
    for rank, doc in enumerate(hyde or [], 1):
        scores[doc] = scores.get(doc, 0) + .2 / (60 + rank)
    return sorted(scores, key=lambda doc: (-scores[doc], doc))


class Meter:
    def __init__(self):
        self.tokens = self.calls = 0
        self.halted = False

    def check(self):
        if self.halted or self.tokens >= 150000:
            raise RuntimeError("run stopped")

    def record(self, response):
        self.halted = True
        n = response.usage.total_tokens
        if not isinstance(n, int) or n <= 0:
            raise RuntimeError("usage unavailable")
        self.tokens += n
        self.calls += 1
        self.halted = False


def run(out, report, meter):
    os.environ["RAGAS_DO_NOT_TRACK"] = "true"
    os.environ["LANGCHAIN_TRACING_V2"] = "false"
    from openai import OpenAI
    from ragas.dataset_schema import SingleTurnSample
    from ragas.llms import BaseRagasLLM
    from ragas.embeddings import BaseRagasEmbeddings
    from ragas.metrics import Faithfulness, ResponseRelevancy, LLMContextPrecisionWithReference
    from langchain_core.outputs import Generation, LLMResult

    config = json.loads(Path(__file__).with_name("configs").joinpath("bailian_models.json").read_text("utf8"))
    models = report["models"] = {key: config[key + "_model"]["name"] for key in ("judge", "answer", "embedding")}
    client = OpenAI(api_key=os.environ["DASHSCOPE_API_KEY"],
                    base_url="https://dashscope.aliyuncs.com/compatible-mode/v1", max_retries=0, timeout=75)

    def chat(system, prompt, model="judge", limit=1600):
        meter.check()
        meter.halted = True
        r = client.chat.completions.create(model=models[model], temperature=0, max_tokens=limit,
            extra_body={"enable_thinking": False}, messages=[{"role": "system", "content": system},
                                                             {"role": "user", "content": prompt}])
        meter.record(r)
        value = r.choices[0].message.content
        if not value or not value.strip() or r.choices[0].finish_reason != "stop":
            meter.halted = True
            raise RuntimeError("incomplete response")
        return value.strip()

    class Judge(BaseRagasLLM):
        def generate_text(self, prompt, n=1, **kwargs):
            return LLMResult(generations=[[Generation(text=chat("Follow the supplied evaluation rubric. Output only valid JSON.", prompt.to_string()))
                                           for _ in range(n)]])
        async def agenerate_text(self, prompt, **kwargs):
            return self.generate_text(prompt, **kwargs)
        async def generate(self, prompt, **kwargs):
            return self.generate_text(prompt, **kwargs)

    class Vectors(BaseRagasEmbeddings):
        def embed_documents(self, texts):
            vectors = []
            for i in range(0, len(texts), 5):
                meter.check()
                meter.halted = True
                r = client.embeddings.create(input=texts[i:i+5], model=models["embedding"], dimensions=1024)
                meter.record(r)
                vectors.extend(x.embedding for x in sorted(r.data, key=lambda x: x.index))
            if len(vectors) != len(texts):
                raise RuntimeError("embedding count")
            return vectors
        def embed_query(self, text):
            return self.embed_documents([text])[0]
        async def aembed_query(self, text):
            return self.embed_query(text)
        async def aembed_documents(self, texts):
            return self.embed_documents(texts)

    judge, embed = Judge(), Vectors()
    metrics = {"faithfulness": Faithfulness(llm=judge),
               "answer_relevancy": ResponseRelevancy(llm=judge, embeddings=embed),
               "context_precision": LLMContextPrecisionWithReference(llm=judge)}
    docs = [ref for _, ref in CASES] + DISTRACTORS
    vectors = embed.embed_documents(docs)

    def rank(text):
        v = embed.embed_query(text)
        def sim(i):
            return sum(a*b for a,b in zip(v, vectors[i])) / math.sqrt(sum(x*x for x in vectors[i]))
        return sorted(range(len(docs)), key=sim, reverse=True)

    for i, (question, ref) in enumerate(CASES):
        report["stage"] = "retrieval"
        dense = rank(question)
        hypothesis = chat("为检索写一段假设性说明，涵盖用户问题的关键词和专业术语。它不是真实证据。用一句话概括，限60字，不分点。", question, limit=512)
        rankings = {"off": fuse(dense), "on": fuse(dense, rank(hypothesis))}
        for arm, order in rankings.items():
            r = order.index(i) + 1
            report["rows"].append(dict(case=i, arm=arm, rank=r, top=order[:2], recall10=int(r<=10), mrr=1/r))
    cache = {}
    for row in report["rows"]:
        i = row["case"]
        question, ref = CASES[i]
        key = (i, *row["top"])
        row["reused_identical_input"] = key in cache
        if key not in cache:
            contexts = [docs[j] for j in row["top"]]
            report["stage"] = "answer"
            answer = chat("只依据资料简短回答，缺证时说明无法确定。", question + "\n资料：" + "\n".join(contexts), "answer", 300)
            sample = SingleTurnSample(user_input=question, response=answer, reference=ref, retrieved_contexts=contexts)
            scores = {}
            for name, metric in metrics.items():
                report["stage"] = name
                score = float(metric.single_turn_score(sample))
                if not math.isfinite(score):
                    raise RuntimeError("unscored sample")
                scores[name] = score
            cache[key] = scores
        row.update(cache[key])
        print(i, row["arm"], meter.tokens, flush=True)
    report["means"] = {arm: {k: sum(row[k] for row in report["rows"] if row["arm"] == arm)/len(CASES)
                               for k in ["recall10","mrr",*metrics]} for arm in ["off","on"]}
    report["stage"] = "complete"


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--live", action="store_true", required=True)
    cli.add_argument("--out", type=Path, required=True)
    cli.add_argument("--prior", type=Path)
    args = cli.parse_args()
    meter = Meter()
    if args.prior:
        previous = json.loads(args.prior.read_text("utf8"))
        meter.tokens = previous["reported_tokens"]
        meter.calls = previous["reported_calls"]
        assert meter.tokens >= 0 and meter.calls >= 0
    report = {"prior_tokens":meter.tokens, "prior_calls":meter.calls, "stage":"setup", "rows":[], "design":"synthetic dense vs dense+HyDE RRF, top 2, shared identical inputs"}
    with args.out.open("x", encoding="utf8") as out:
        try:
            run(out, report, meter)
        except Exception as e:
            print("Stopped", report["stage"], type(e).__name__, getattr(e, "status_code", None))
            raise SystemExit(1)
        finally:
            report.update(reported_tokens=meter.tokens, reported_calls=meter.calls)
            json.dump(report, out, indent=2, allow_nan=False)

