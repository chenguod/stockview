#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
抓 CoinGlass 币种页的场外定价快照（无需登录 / 无需 API key / 无加密）。

原理：https://www.coinglass.com/zh/currencies/<SYMBOL> 是 Next.js 服务端渲染，
     页面里的 <script id="__NEXT_DATA__"> 直接带 pageProps.snap 结构化快照。

用法：
    python fetch_coinglass.py            # 默认 MINIMAX
    python fetch_coinglass.py BTC ETH    # 多个
    python fetch_coinglass.py MINIMAX --json   # 输出原始 JSON

说明：
    - price 是**美元**计价（MINIMAX 的来源是 Binance MINIMAXUSDT 永续）；
    - legend.coinglass.com 上的 MINIMAXHKD 是港元 1:1 计价，数值 = USD × USD/HKD；
    - 港股闭市后这个价格仍在动，是 MiniMax 的 7x24 场外定价参考。
"""
import json
import re
import sys
import urllib.request

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")


def fetch_snap(symbol, lang="zh"):
    url = f"https://www.coinglass.com/{lang}/currencies/{symbol}"
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Accept-Language": "zh-CN,zh;q=0.9",
    })
    with urllib.request.urlopen(req, timeout=30) as resp:
        html = resp.read().decode("utf-8", "replace")
    m = re.search(r'<script id="__NEXT_DATA__"[^>]*>(.*?)</script>', html, re.S)
    if not m:
        raise RuntimeError("页面里没有 __NEXT_DATA__（站点结构可能变了）")
    data = json.loads(m.group(1))
    snap = data.get("props", {}).get("pageProps", {}).get("snap")
    if not snap:
        raise RuntimeError(f"没有 snap 数据（symbol={symbol} 可能不存在）")
    return snap


def pretty(snap):
    def g(k, default="--"):
        v = snap.get(k)
        return default if v is None else v

    ut = snap.get("updateTime")
    ts = "--"
    if isinstance(ut, (int, float)) and ut > 0:
        import datetime
        ts = datetime.datetime.fromtimestamp(ut / 1000, datetime.timezone(datetime.timedelta(hours=8))) \
            .strftime("%Y-%m-%d %H:%M:%S")

    perf = snap.get("performance") or {}
    liq = snap.get("liquidation24h") or {}
    return "\n".join([
        f"  {g('name')} ({g('symbol')})",
        f"    价格        {g('price')} USD        [来源 {g('priceSource')}]",
        f"    24h 涨跌    {g('priceChangePercent24h')}%",
        f"    24h 高/低   {g('high24h')} / {g('low24h')}",
        f"    历史最高    {g('ath')}",
        f"    市值        {g('marketCap')}",
        f"    24h 合约额  {g('futuresVolUsd')}",
        f"    持仓量 OI   {g('openInterest')}",
        f"    资金费率    {g('fundingRate')}%  (年化 {g('fundingRateAnnualized')}%)",
        f"    24h 爆仓    多 {liq.get('long')} / 空 {liq.get('short')}",
        f"    4h 涨跌     {perf.get('h4')}%",
        f"    数据时间    {ts}",
    ])


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    as_json = "--json" in sys.argv
    symbols = args or ["MINIMAX"]
    for s in symbols:
        try:
            snap = fetch_snap(s)
            if as_json:
                print(json.dumps(snap, ensure_ascii=False, indent=2))
            else:
                print(pretty(snap))
        except Exception as e:
            print(f"  {s}: 失败 {type(e).__name__}: {e}")
        print()


if __name__ == "__main__":
    main()
