'use strict';
/**
 * EcoSenseX assistant, Tier 2 (implementation guide for Sam; Gemini API mode, 2026-11-25).
 *
 * The app writes participants/{pid}/helpQuestions/{qid} with status "pending". This function
 * runs the required checks in order, asks the model only when every check passes, and writes the
 * question back as "answered" or "escalated". Every "no" is a hand-off to KakaoTalk. Only this
 * server writes answers (Firestore rules forbid the app). Outcomes are logged to assistantLogs
 * without question text and expire automatically (TTL on expireAt).
 *
 * Settings: studyConfig/{STUDY_ID} — assistantMode ("off" | "shadow" | "api" | "self_hosted"),
 * modelBackend ("gemini_api" | "vertex"), geminiModel, minConfidence, modelTimeoutSec.
 * Secret: GEMINI_API_KEY (firebase functions:secrets:set GEMINI_API_KEY), paid tier only.
 */
const { onDocumentCreated } = require('firebase-functions/v2/firestore');
const { defineSecret, defineString } = require('firebase-functions/params');
const logger = require('firebase-functions/logger');
const { initializeApp } = require('firebase-admin/app');
const { getFirestore, FieldValue, Timestamp } = require('firebase-admin/firestore');
const { createModel } = require('./model');
const { decide, startOfDayKst } = require('./decide');

initializeApp();
const db = getFirestore();

const GEMINI_API_KEY = defineSecret('GEMINI_API_KEY');
// Must match the Firestore database location (e.g. asia-northeast3 for Seoul; nam5 → us-central1).
const REGION = defineString('ASSISTANT_REGION', { default: 'asia-northeast3' });
const STUDY_ID = 'agentsense-testbed';
const LOG_TTL_DAYS = 90;

async function studyConfig() {
  const d = await db.collection('studyConfig').doc(STUDY_ID).get();
  return d.exists ? d.data() : {};
}

exports.answerHelpQuestion = onDocumentCreated({
  document: 'participants/{pid}/helpQuestions/{qid}',
  region: REGION,
  secrets: [GEMINI_API_KEY],
  timeoutSeconds: 60,
  memory: '256MiB',
  maxInstances: 5,
}, async (event) => {
  const snap = event.data;
  if (!snap) return;
  const ref = snap.ref;
  const started = Date.now();

  // Triggers can fire more than once: claim the question exactly once.
  const claimed = await db.runTransaction(async (tx) => {
    const cur = await tx.get(ref);
    if (!cur.exists || cur.get('status') !== 'pending') return null;
    tx.update(ref, { status: 'processing' });
    return cur.data();
  });
  if (!claimed) return;

  let result;
  try {
    const cfg = await studyConfig();
    const askedToday = (await ref.parent.where('createdAt', '>=', startOfDayKst()).count().get()).data().count;
    result = await decide(claimed, {
      cfg, askedToday,
      modelFactory: (c) => createModel(c, { apiKey: GEMINI_API_KEY.value(), project: process.env.GCLOUD_PROJECT }),
    });
  } catch (e) {
    result = { status: 'escalated', reason: 'server_error', matches: [], error: e.message };
  }

  const matchedDocs = result.matches.map((m) => m.id);
  const topScore = result.matches[0] ? Math.round(result.matches[0].score * 100) / 100 : 0;
  await ref.update({
    status: result.status,
    answer: result.answer || null,
    escalationReason: result.status === 'escalated' ? result.reason : null,
    answeredAt: FieldValue.serverTimestamp(),
    server: {
      topic: result.topic || null, matchedDocs, topScore,
      confidence: result.confidence ?? null, model: result.model || null, ms: Date.now() - started,
      error: result.error ? String(result.error).slice(0, 300) : null,
    },
  });
  // Outcome log for answer/escalation rates: no question or answer text.
  await db.collection('assistantLogs').add({
    studyId: STUDY_ID, status: result.status, reason: result.reason, topic: result.topic || null,
    language: claimed.language || null, issue: claimed.issue || null, matchedDocs, topScore,
    confidence: result.confidence ?? null, model: result.model || null, ms: Date.now() - started,
    error: result.error ? String(result.error).slice(0, 300) : null,
    at: FieldValue.serverTimestamp(),
    expireAt: Timestamp.fromMillis(Date.now() + LOG_TTL_DAYS * 86400e3),
  });
  if (result.error) logger.warn('assistant hand-off', { reason: result.reason, error: result.error });
});

