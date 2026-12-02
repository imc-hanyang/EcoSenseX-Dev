'use strict';
/** The assistant's decision (checks 1–6 and answer checks), separate from Firestore so it is unit-tested. */
const rules = require('./rules');

const index = new rules.Index(require('./approved_docs.json').documents);

/** Start of today in Korea (the study's day boundary for the per-participant limit). */
function startOfDayKst(now = Date.now()) {
  const kst = new Date(now + 9 * 3600e3);
  return new Date(Date.UTC(kst.getUTCFullYear(), kst.getUTCMonth(), kst.getUTCDate()) - 9 * 3600e3);
}

/**
 * The decision, separated from Firestore so it is unit-tested with a fake model.
 * Returns { status, answer?, reason, topic?, matches, confidence?, model? }.
 */
async function decide(q, { cfg, askedToday, modelFactory }) {
  const mode = String(cfg.assistantMode || 'api').toLowerCase().replace('-', '_');
  const pre = rules.preModel(q.question || '', { mode, askedToday, index });
  if (!pre.pass) return { status: 'escalated', reason: pre.reason, topic: pre.topic || null, matches: [] };

  let model;
  try { model = modelFactory(cfg); } catch (e) { return { status: 'escalated', reason: 'model_unavailable', matches: pre.matches, error: e.message }; }

  let out;
  try {                                                                                          // 6
    out = await model.answer({
      passages: pre.matches.map((m) => index.get(m.id)),
      question: pre.cleaned,
      language: q.language === 'ko' ? 'ko' : 'en',
      phoneModel: q.phoneModel, androidVersion: q.androidVersion, issue: q.issue,
    });
  } catch (e) {
    return { status: 'escalated', reason: 'model_error', matches: pre.matches, model: model.name, error: e.message };
  }
  const minConfidence = Number.isFinite(cfg.minConfidence) ? cfg.minConfidence : 0.6;
  const base = { matches: pre.matches, model: model.name, confidence: out.confidence };
  if (out.needsPerson) return { ...base, status: 'escalated', reason: 'model_needs_person' };
  if (!out.answer) return { ...base, status: 'escalated', reason: 'empty_answer' };
  if (out.confidence < minConfidence) return { ...base, status: 'escalated', reason: 'low_confidence' };
  if (rules.CLAIMS_ACTION.test(out.answer)) return { ...base, status: 'escalated', reason: 'claims_action' };
  if (rules.personTopic(out.answer) === 'injection') return { ...base, status: 'escalated', reason: 'answer_rejected' };
  return { ...base, status: 'answered', reason: 'answered', answer: out.answer.slice(0, 1200), usedDocs: out.usedDocs };
}

module.exports = { decide, startOfDayKst, index };
