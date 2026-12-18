// Keep the changed OCR module graph on one version even if an older PWA
// service worker still serves unversioned JS from its stale cache.
import { createFundMatchSession, detectAlipayHoldingSourceEvidence, matchFundCandidate, normalizeFundName } from './alipay-ocr-parser.js?v=16.0.4';
import { loadFundCatalog } from './fund-catalog.js?v=16.0.4';
import {
  createHoldingImportPlan,
  holdingImportReviewStatus,
  importPlanSummary,
  isTrustedHoldingMatch,
  resolveCandidateSelectionAction,
  setHoldingImportRowEnabled,
  validateHoldingImportPlan,
} from './holding-import-plan.js?v=16.0.4';
import { reconstructOcrTableLayout } from './ocr-table-layout.js?v=16.0.4';
import { detectOcrCapabilities } from './ocr/capability.js';
import {
  classifyOcrPerformanceError,
  recordOcrPerformance,
  updateLatestOcrPerformance,
} from './ocr/performance-ledger.js';
import { runStartupIntegrityChecks } from './resilience.js';
import { safeRemoveItem, safeSetItem } from './storage.js';
import { loadHoldingsRepository, withHoldingsLock } from './storage/holdings-repository.js';
import { commitConfirmedImport } from './ocr/import-transaction.js?v=16.0.4';
import { createOcrPageGuard } from './ocr/page-guard.js';

const CACHE_KEY = 'fuyu_funds_cache_v1';
const OCR_IMPORT_PENDING_KEY = 'fuyu_ocr_import_pending_v1';

let activeSession = 0;
let paddleOcrModulePromise = null;
let activeRecognitionTask = null;
let importInProgress = false;
let activeMatchSession = null;
let pageGuard = null;
let state = { rows: [], catalogWarning: '' };

function monotonicNow() {
  const value = globalThis.performance?.now?.();
  return Number.isFinite(value) ? value : Date.now();
}

function capabilityClass() {
  try {
    const capabilities = detectOcrCapabilities(globalThis);
    if (capabilities.webgpu.supported) return 'webgpu';
    if (capabilities.wasm.supported) return 'wasm_only';
    return 'unsupported';
  } catch (_) {
    return 'unknown';
  }
}

function createPerformanceRun() {
  return {
    capabilityClass: capabilityClass(),
    backend: 'none',
    webgpuAttempted: false,
    fallback: false,
    fallbackReason: 'none',
    errorCategory: 'none',
    imageWidth: 0,
    imageHeight: 0,
    tileCount: 0,
    coldInitMs: 0,
    warmInitMs: 0,
    preprocessMs: 0,
    detectionMs: 0,
    recognitionMs: 0,
    layoutMs: 0,
    parseMs: 0,
    catalogLoadMs: 0,
    matchMs: 0,
    commitMs: 0,
    totalMs: 0,
    blockCount: 0,
  };
}

const PERFORMANCE_NUMERIC_FIELDS = Object.freeze([
  'imageWidth', 'imageHeight', 'tileCount', 'coldInitMs', 'warmInitMs',
  'preprocessMs', 'detectionMs', 'recognitionMs', 'layoutMs', 'parseMs',
  'catalogLoadMs', 'matchMs', 'commitMs', 'totalMs', 'blockCount',
]);

function mergeRecognitionPerformance(target, source) {
  if (!source || typeof source !== 'object' || Array.isArray(source)) return;
  if (source.capabilityClass === 'webgpu' || source.capabilityClass === 'wasm_only'
    || source.capabilityClass === 'unsupported' || source.capabilityClass === 'unknown') {
    target.capabilityClass = source.capabilityClass;
  }
  if (source.backend === 'webgpu' || source.backend === 'wasm' || source.backend === 'none') {
    target.backend = source.backend;
  }
  if (typeof source.webgpuAttempted === 'boolean') target.webgpuAttempted = source.webgpuAttempted;
  if (typeof source.fallback === 'boolean') {
    target.fallback = source.fallback;
    if (source.fallbackReason === 'backend_unavailable' || source.fallbackReason === 'initialization_failed'
      || source.fallbackReason === 'unknown' || source.fallbackReason === 'none') {
      target.fallbackReason = source.fallback ? source.fallbackReason : 'none';
    } else {
      target.fallbackReason = source.fallback ? 'unknown' : 'none';
    }
  }
  for (const field of PERFORMANCE_NUMERIC_FIELDS) {
    if (typeof source[field] === 'number' && Number.isFinite(source[field])) {
      target[field] = source[field];
    }
  }
}

function element(id) {
  return document.getElementById(id);
}

function escapeHtml(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function finite(value) {
  if (value == null || typeof value === 'boolean') return null;
  if (typeof value === 'string' && !value.trim()) return null;
  const number = Number(value);
  return Number.isFinite(number) ? number : null;
}

function formatSnapshot(value, suffix = '') {
  const number = finite(value);
  if (number == null) return '未识别';
  const sign = number > 0 ? '+' : '';
  return `${sign}${number.toLocaleString('zh-CN', { maximumFractionDigits: 2 })}${suffix}`;
}

function setStatus(message, { working = false, error = false } = {}) {
  const status = element('ocr-import-status');
  status.textContent = message;
  status.classList.toggle('working', working);
  status.classList.toggle('error', error);
}

function setRecognitionControlsDisabled(disabled) {
  ['ocr-image-input', 'ocr-import-pick', 'ocr-import-retry', 'ocr-import-confirm'].forEach(id => {
    const control = element(id);
    if (control) control.disabled = disabled;
  });
}

function beginRecognitionTask() {
  if (activeRecognitionTask) return null;
  const task = { session: ++activeSession, controller: new AbortController() };
  activeRecognitionTask = task;
  setRecognitionControlsDisabled(true);
  const cancel = element('ocr-import-cancel');
  if (cancel) { cancel.hidden = false; cancel.disabled = false; }
  return task;
}

function finishRecognitionTask(task) {
  if (activeRecognitionTask !== task) return;
  activeRecognitionTask = null;
  setRecognitionControlsDisabled(false);
  const cancel = element('ocr-import-cancel');
  if (cancel) { cancel.hidden = true; cancel.disabled = false; }
  if (task.cancelRequested) {
    renderIntro();
    setStatus('已取消识别。请选择截图后重试。');
  }
}

function isRecognitionTaskCurrent(task) {
  return activeRecognitionTask === task && task.session === activeSession && !task.controller.signal.aborted;
}

async function currentHoldings() {
  try {
    // This page can be opened directly, so it must run the same conservative
    // integrity gate as the main entry before it ever writes a merged batch.
    const result = await withHoldingsLock(() => {
      const checked = runStartupIntegrityChecks(globalThis.localStorage);
      if (checked.preservePrimary) return null;
      const loaded = loadHoldingsRepository(globalThis.localStorage, { cacheKey: CACHE_KEY });
      if (!loaded.ok || !loaded.document || !Array.isArray(loaded.legacy)) return null;
      return {
        document: loaded.document,
        holdings: loaded.legacy.map(item => ({ ...item })),
      };
    });
    return result?.document ? result : null;
  } catch (_) {
    return null;
  }
}

function renderIntro() {
  state = { rows: [], catalogWarning: '' };
  element('ocr-import-body').innerHTML = `
    <div class="ocr-results-summary">
      <strong>开始前请确认</strong><br>
      请选择带有支付宝标识的完整「基金持有」页面截图。图片只在此独立页面的本机内存中处理；系统不会根据估值猜测份额。为避免手机内存溢出，超过 16 Mi像素（16,777,216 像素）的超长截图仍需裁剪后分次识别。
    </div>`;
  element('ocr-import-confirm').hidden = true;
  element('ocr-import-retry').hidden = true;
  element('ocr-import-pick').hidden = false;
  setStatus('请选择一张带支付宝或蚂蚁财富标识的完整基金持有截图。');
}

function setWorking(session, phase) {
  if (session !== activeSession) return;
  const labels = {
    preparing: '正在本机读取并优化截图…',
    'loading-engine': '正在加载本地识别组件…',
    'loading-core': '正在加载本地识别核心…',
    'loading-language': '正在加载中文识别数据…',
    'loading-models': '正在加载本地中文识别模型…',
    initializing: '正在初始化本地识别器…',
    'webgpu-fallback': '本机加速不可用，正在切换兼容识别…',
    recognizing: '正在本机识别文字…',
    matching: '正在核对基金代码与名称…',
  };
  setStatus(labels[phase] || '正在本机处理截图…', { working: true });
}

function buildPaddleHoldingCandidates(recognition, catalog, matchSession) {
  const holdingsTokens = (Array.isArray(recognition?.tokens) ? recognition.tokens : [])
    .filter(token => token && token.region === 'holdings');
  const layoutStartedAt = monotonicNow();
  let matchMs = 0;
  const layout = reconstructOcrTableLayout({
    tokens: holdingsTokens,
    imageWidth: recognition?.imageWidth,
    matchFund(name) {
      const startedAt = monotonicNow();
      try {
        return matchSession
          ? matchSession.match({ name })
          : matchFundCandidate({ name }, catalog, { fuzzyThreshold: 0.78, ambiguityGap: 0.06 });
      } finally {
        matchMs += monotonicNow() - startedAt;
      }
    },
  });
  const layoutMs = Math.max(0, monotonicNow() - layoutStartedAt - matchMs);
  const parseStartedAt = monotonicNow();
  const holdings = layout.previewRows.map(row => {
    const warnings = Array.isArray(row.match?.warnings) ? [...row.match.warnings] : [];
    if (!layout.schema.header.reliable) {
      warnings.push('表头未完整识别，金额与收益按支付宝三列布局定位，请逐项核对');
    }
    if (!layout.schema.geometry.reliable) {
      warnings.push('本行列位置证据不足，未识别字段保持为空');
    }
    return {
      code: row.match?.code || null,
      name: row.name || null,
      rawFundName: row.name || null,
      normalizedName: normalizeFundName(row.name),
      holdingAmount: row.holdingAmount,
      holdingProfit: row.holdingProfit,
      holdingProfitRate: row.holdingProfitRate,
      dailyProfit: row.dailyProfit,
      match: row.match,
      semanticReliable: row.semanticReliable === true,
      risks: {
        identityUncertain: !isTrustedHoldingMatch(row.match)
          || (row.match.strategy !== 'verified_alias' && normalizeFundName(row.name) !== normalizeFundName(row.match.name)),
        shareClassUncertain: row.match?.status !== 'matched' && row.match?.strategy !== 'currency_ambiguous'
          && (row.match?.candidates?.length || 0) > 1,
        currencyUncertain: row.match?.strategy === 'currency_ambiguous',
        numericAmbiguous: row.evidence?.middle > 2 || row.evidence?.right > 2,
        signUncertain: row.risks?.signUncertain === true,
      },
      warnings,
      bbox: row.bbox,
    };
  });
  const detection = detectAlipayHoldingSourceEvidence({
    tokens: recognition.tokens,
    holdings,
    tableLayout: layout.schema.header.reliable,
  });
  return {
    detection,
    holdings,
    layout,
    performance: {
      layoutMs,
      parseMs: monotonic…6095 tokens truncated…d.ok) return checked;
    const result = applyHoldingImportPlan(loaded.legacy, rows);
    if (!result.ok || !result.applied) return result;
    if (beforeSave && beforeSave() !== true) return { ok: false, reason: 'pending_flag_failed' };
    const saved = saveLegacyHoldingsTransaction(storage, result.holdings, {
      cacheKey,
      expectedDocument: loaded.document,
    });
    return { ...saved, applied: saved.ok ? result.applied : 0 };
  }, { locks });
}
