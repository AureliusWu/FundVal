import { normalizeGoldQuote, normalizeGoldDaily } from './index-quote.js';
import { parseQuoteTimestamp } from './quote-contract.js';

export async function fetchGoldFromEastmoney(signal, dispatch, request) {
  const read = url => dispatch(async requestSignal => {
    try {
      const response = await request(url, { signal: requestSignal, credentials: 'omit', cache: 'no-store' });
      if (!response.ok) return null;
      const json = await response.json();
      return json?.rc === 0 ? json.data : null;
    } catch (error) {
      if (requestSignal?.aborted || signal?.aborted) throw error;
      return null;
    }
  });
  // 118.AU9999 is the SGE spot contract. Never probe similarly named futures,
  // international gold, or a different market as a substitute.
  const tick = await read('https://push2.eastmoney.com/api/qt/stock/get?secid=118.AU9999&fields=f43,f57,f60,f107,f124,f170&fltt=2');
  const q = tick?.f57 === 'AU9999' && tick.f107 === 118 ? normalizeGoldQuote(tick) : null;
  const ts = parseQuoteTimestamp(q?.observedAt);
  const timed = ts != null && ts <= Date.now() && Date.now() - ts <= 7 * 86400000 ? q : null;
  if (timed?.status === 'current') return { ...timed, market: tick.f107 };
  const history = await read('https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=118.AU9999&klt=101&fqt=0&lmt=2&end=20500101&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61');
  const daily = normalizeGoldDaily(history);
  const tickDate = timed && new Date(ts + 8 * 3600000).toISOString().slice(0, 10);
  return daily && (!timed || daily.dailyDate > tickDate) ? { ...daily, market: history.market }
    : timed ? { ...timed, market: tick.f107 } : null;
}
