"""Draw the README charts from docs/benchmarks.csv, each in a light and a dark version.

The charts show the measurements with the scripts in reference UTxOs (the CSV series without the
``-attached`` suffix).

Run as ``task charts`` (``python3 scripts/charts/plot.py``) from the repository root, after
``sbt "bench/runMain smtt.bench.Compare"`` has written the CSV. Writes ``docs/img/<chart>-light.svg``
and ``docs/img/<chart>-dark.svg``: transparent background, text and axes in a color that reads on
the background of that GitHub theme, blue for SMTT and orange for the linked list (both pairs pass
a colorblind check against their background).
"""

import csv
import sys
from dataclasses import dataclass
from pathlib import Path

import matplotlib

matplotlib.use("svg")
import matplotlib.pyplot as plt  # noqa: E402

CSV = Path("docs/benchmarks.csv")
OUT = Path("docs/img")
MIXED = "Inserts mixed with data writes"
NAME_THRESHOLD = "smtt-32"
LOOKUP_SERIES = ("smtt-4", "list")
CONTENTION_SERIES = ("smtt-4", "list")


@dataclass(frozen=True)
class Theme:
    """The colors of one GitHub theme."""

    name: str
    text: str
    muted: str
    grid: str
    smtt: str
    list: str


THEMES = (
    Theme("light", "#1f2328", "#59636e", "#d1d9e0", "#0072B2", "#D55E00"),
    Theme("dark", "#e6edf3", "#9198a1", "#3d444d", "#338ced", "#e76624"),
)


def read(path: Path) -> list[dict[str, str]]:
    """The rows of the CSV, without its comment lines."""
    with path.open(encoding="utf-8") as f:
        return list(csv.DictReader(line for line in f if not line.startswith("#")))


def value(rows: list[dict[str, str]], section: str, item: str, series: str, metric: str) -> float:
    """The one value of the CSV at these coordinates."""
    found = [
        float(r["value"])
        for r in rows
        if (r["section"], r["item"], r["series"], r["metric"]) == (section, item, series, metric)
    ]
    if len(found) != 1:
        raise KeyError(f"{len(found)} values for {section}, {item}, {series}, {metric}")
    return found[0]


def styled(theme: Theme, width: float, height: float) -> tuple[plt.Figure, plt.Axes]:
    """A figure in the colors of `theme`, with recessive axes and grid."""
    plt.rcParams.update(
        {
            "svg.hashsalt": "smtt",
            "svg.fonttype": "path",
            "font.family": "DejaVu Sans",
            "font.size": 10,
            "text.color": theme.text,
            "axes.labelcolor": theme.text,
            "xtick.color": theme.muted,
            "ytick.color": theme.text,
            "axes.edgecolor": theme.grid,
        }
    )
    fig, ax = plt.subplots(figsize=(width, height))
    fig.patch.set_alpha(0)
    ax.set_facecolor("none")
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    ax.tick_params(length=0)
    ax.grid(axis="x", color=theme.grid, linewidth=0.6)
    ax.set_axisbelow(True)
    return fig, ax


def save(fig: plt.Figure, name: str, theme: Theme) -> None:
    """Writes the chart, with no date in it, so a rerun on the same numbers changes nothing."""
    OUT.mkdir(parents=True, exist_ok=True)
    fig.tight_layout()
    fig.savefig(OUT / f"{name}-{theme.name}.svg", transparent=True, metadata={"Date": None})
    plt.close(fig)


def bars(
    ax: plt.Axes, labels: list[str], values: list[float], colors: list[str], unit: str, height: float = 0.6
) -> None:
    """Horizontal bars, top to bottom in the order given, each labeled with its value."""
    ys = list(range(len(labels)))[::-1]
    ax.barh(ys, values, height=height, color=colors)
    ax.set_yticks(ys, labels)
    right = max(values)
    for y, v in zip(ys, values):
        ax.text(v + right * 0.01, y, f"{v:.2f}{unit}", va="center", fontsize=9)
    ax.set_xlim(0, right * 1.18)


def fees(rows: list[dict[str, str]], theme: Theme) -> None:
    """Chart 1: the fee of each operation."""
    ops = [
        r["item"]
        for r in rows
        if (r["section"], r["series"], r["metric"]) == ("operation", "smtt", "fee_lovelace")
    ]
    fig, ax = styled(theme, 7.5, 3.6)
    values = [value(rows, "operation", op, "smtt", "fee_lovelace") / 1e6 for op in ops]
    bars(ax, ops, values, [theme.smtt] * len(ops), " ADA")
    ax.set_xlabel("Fee with reference scripts (ADA)")
    save(fig, "fees", theme)


def lookups(rows: list[dict[str, str]], theme: Theme) -> None:
    """Chart 2: the requests to find where a key goes, as the keys grow."""
    keys = sorted({int(r["item"]) for r in rows if r["section"] == "lookups"})
    fig, ax = styled(theme, 7.5, 3.6)
    ax.grid(axis="y", color=theme.grid, linewidth=0.6)
    labels = {"smtt-4": "SMTT, threshold 4", "list": "Linked list"}
    colors = {"smtt-4": theme.smtt, "list": theme.list}
    for series in LOOKUP_SERIES:
        ys = [value(rows, "lookups", str(n), series, "requests") for n in keys]
        ax.plot(keys, ys, color=colors[series], linewidth=2, marker="o", markersize=4)
        ax.annotate(
            labels[series],
            (keys[-1], ys[-1]),
            xytext=(-14, 10) if series == "list" else (-6, -14),
            textcoords="offset points",
            ha="right",
            va="center",
            color=theme.text,
        )
    ax.set_xscale("log")
    ax.set_yscale("log")
    ax.set_xlim(keys[0] / 1.3, keys[-1] * 1.3)
    ax.margins(y=0.15)
    ax.set_xlabel("Keys in the structure (log scale)")
    ax.set_ylabel("Blockfrost requests per insert (log scale)")
    save(fig, "lookups", theme)


def contention(rows: list[dict[str, str]], theme: Theme) -> None:
    """Chart 3: the rejections of the mixed workload, by the kinds that collided."""
    causes = [
        ("of which an insert or split lost to another", "Insert against insert"),
        ("of which a data write and an insert or split collided", "Data write against insert"),
        ("of which two data writes collided", "Data write against data write"),
    ]
    labels = {"smtt-4": "SMTT, threshold 4", "list": "Linked list"}
    colors = {"smtt-4": theme.smtt, "list": theme.list}
    fig, ax = styled(theme, 7.5, 3.0)
    height = 0.36
    top = max(value(rows, "comparison", MIXED, s, m) for s in CONTENTION_SERIES for m, _ in causes)
    for i, series in enumerate(CONTENTION_SERIES):
        for j, (metric, _) in enumerate(causes):
            y = len(causes) - 1 - j + (height / 2 if i == 0 else -height / 2)
            v = value(rows, "comparison", MIXED, series, metric)
            ax.barh(y, v, height=height * 0.9, color=colors[series], label=labels[series] if j == 0 else None)
            ax.text(v + top * 0.01, y, f"{v:.0f}", va="center", fontsize=9)
    ax.set_yticks(range(len(causes))[::-1], [c for _, c in causes])
    ax.set_xlim(0, top * 1.15)
    ax.set_xlabel("Transactions rejected, input already spent (count)")
    ax.legend(frameon=False, loc="lower center", bbox_to_anchor=(0.5, 1.0), ncol=2)
    save(fig, "contention", theme)


def name_cost(rows: list[dict[str, str]], theme: Theme) -> None:
    """Chart 4: the lovelace a used name keeps locked for good."""
    items = [
        ("SMTT, with the tombstone", NAME_THRESHOLD, theme.smtt),
        ("SMTT, without the tombstone", NAME_THRESHOLD, theme.smtt),
        ("Linked list, one node", "list", theme.list),
    ]
    fig, ax = styled(theme, 7.5, 2.4)
    values = [value(rows, "name", item, series, "lovelace") / 1e6 for item, series, _ in items]
    bars(ax, [item for item, _, _ in items], values, [c for _, _, c in items], " ADA", height=0.45)
    ax.set_xlabel("Locked for good per used name (ADA)")
    save(fig, "name-cost", theme)


def main() -> int:
    """Draws every chart in both themes."""
    rows = read(CSV)
    for theme in THEMES:
        fees(rows, theme)
        lookups(rows, theme)
        contention(rows, theme)
        name_cost(rows, theme)
    return 0


if __name__ == "__main__":
    sys.exit(main())
