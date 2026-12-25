"""用 results/ 里的数字画 README 的图。需要 matplotlib。运行：python3 scripts/make_figure.py"""

import json
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
INK, SOFT, GRID, BLUE, ORANGE, GRAY = "#191919", "#666666", "#e7e7e7", "#257de0", "#f47230", "#9a9a9a"
plt.rcParams.update({
    "font.sans-serif": ["PingFang SC", "Noto Sans CJK SC", "Microsoft YaHei", "Arial Unicode MS", "DejaVu Sans"],
    "font.size": 12, "axes.edgecolor": "#c2c2c2", "text.color": INK, "axes.labelcolor": SOFT,
    "xtick.color": SOFT, "ytick.color": SOFT, "savefig.dpi": 200,
})


def rows(name: str) -> list[dict]:
    return json.loads((ROOT / "results" / name).read_text(encoding="utf-8"))["组提交"]


def main() -> None:
    new, old = rows("benchmark.json"), rows("first/benchmark_v1.json")
    x = [r["线程"] for r in new]
    lines = [
        ("组提交，现在的做法：组长替整组做完", [r["组提交（次/秒）"] for r in new], BLUE),
        ("一个一个提交", [r["一个一个提交（次/秒）"] for r in new], GRAY),
        ("组提交，第一版：每个事务叫醒所有人", [r["组提交（次/秒）"] for r in old], ORANGE),
    ]
    fig, ax = plt.subplots(figsize=(8.4, 4))
    for label, y, color in lines:
        ax.plot(range(len(x)), y, color=color, linewidth=2, marker="o", markersize=7, label=label)
        ax.text(len(x) - 1 + 0.12, y[-1], f"{y[-1]:,}", va="center", color=INK)
    ax.set_xticks(range(len(x)), x)
    ax.set_xlim(-0.2, len(x) - 0.25)
    ax.set_ylim(0, 50_000)
    ax.set_yticks(range(0, 50_001, 10_000), [f"{v:,}" for v in range(0, 50_001, 10_000)])
    ax.yaxis.grid(True, color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    ax.set_xlabel("同时提交的线程")
    ax.set_title("每秒能提交多少个事务", loc="left", fontsize=13, pad=12)
    ax.legend(loc="upper left", frameon=False)
    for side in ("top", "right", "left"):
        ax.spines[side].set_visible(False)
    ax.tick_params(length=0)
    fig.tight_layout()
    out = ROOT / "docs" / "images" / "group_commit.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(out)
    print("完成：", out)


if __name__ == "__main__":
    main()
