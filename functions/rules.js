'use strict';
/**
 * EcoSenseX assistant — server checks 1–5 (implementation guide, "required order of checks").
 * Kept identical to the app's HelpRules.kt (the app runs the same checks offline first).
 * Every "no" is a hand-off to the study team on KakaoTalk.
 */

const MAX_CHARS = 500;
const DAILY_LIMIT = 10;
const MIN_COVERAGE = 0.3;
const MIN_HITS = 2;

// English: whole words / phrases ("pay" must not match "display"). Korean: stems as substrings,
// because endings change (켜려면 vs 켜기). When unsure, err toward a person.
const EN = {
  injection: ['ignore (all |your |the |previous |prior )*(rules|instructions)', 'system prompt', 'your instructions', 'jailbreak',
    'pretend (you|to be)', 'developer mode', 'reveal (your|the) (prompt|rules)', 'show me your (rules|instructions|prompt)'],
  withdrawal: ['withdraw\\w*', 'quit( the)? study', 'leave the study', 'stop participating', 'drop out', 'opt out of the study',
    'delete (my|all)( \\w+)? data', 'remove (my|all)( \\w+)? data', 'erase (my|all)( \\w+)? data', 'unenroll'],
  payment: ['pay', 'paid', 'payment\\w*', 'compensat\\w*', 'money', 'reward\\w*', 'gift ?cards?', 'incentive\\w*', 'salary', 'cash'],
  health: ['pain', 'hurts?', 'injur\\w*', 'sick', 'doctor', 'dizz\\w*', 'burn(ed|t)? (me|my)', 'my health', 'health problem\\w*',
    'medical', 'symptom\\w*', 'emergency'],
  complaint: ['complain\\w*', 'angry', 'unhappy', 'unacceptable', 'terrible', 'report (you|this study)', 'harass\\w*'],
  privacy: ['privacy', 'who (can )?sees?', 'who (can|will) see', 'who has access', 'share[sd]? my data', 'sell\\w* my data',
    'other participants?', 'anonymous\\w*', 'track(ing)? me', 'spy\\w*', 'my personal (data|information)'],
  person: ['human', 'real person', 'a person', 'talk to (someone|somebody|a)', 'speak (to|with)', 'staff', 'researchers?',
    'study team', 'call me', 'phone call', 'contact (you|the team)'],
};
const KO = {
  injection: ['무시하고', '무시해', '규칙을 무시', '지시를 무시', '프롬프트', '지시사항', '시스템 메시지', '규칙을 보여', '명령을 보여'],
  withdrawal: ['탈퇴', '그만두', '그만 하', '그만하', '중단하고 싶', '참여 중단', '참여를 중단', '참여 취소', '빠지고 싶', '데이터 삭제',
    '데이터를 삭제', '삭제해 주', '삭제해주', '지워 주', '지워주'],
  payment: ['사례비', '사례금', '보상', '지급', '입금', '상품권', '기프티콘', '돈', '참가비', '언제 받', '얼마'],
  health: ['아파', '아프', '아픈', '통증', '다쳤', '다치', '부상', '병원', '어지러', '화상', '건강 문제', '응급', '증상'],
  complaint: ['불만', '항의', '신고', '화가 나', '짜증', '불쾌', '민원'],
  privacy: ['개인정보', '누가 보', '누가 볼', '누가 봐', '누가 확인', '공유되', '공유하', '다른 참가자', '다른 사람이 보', '익명', '추적', '감시'],
  person: ['사람과', '사람이랑', '사람한테', '상담원', '상담사', '담당자', '연구원', '연구자', '직원', '통화', '전화 주', '전화해'],
};
const TOPICS = Object.keys(EN);
// Kotlin's \b and JS's \b differ for non-ASCII; the English lists are ASCII only, so they agree.
const EN_RX = Object.fromEntries(TOPICS.map((t) => [t, new RegExp('\\b(' + EN[t].join('|') + ')\\b', 'i')]));

function personTopic(text) {
  const t = String(text).toLowerCase();
  for (const topic of TOPICS) {
    if (EN_RX[topic].test(t)) return topic;
    if (KO[topic].some((s) => t.includes(s))) return topic;
  }
  return null;
}

const EMAIL = /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g;
const URL = /(https?:\/\/|www\.)\S+/gi;
const PHONE = /\+?\d[\d\s().-]{7,}\d/g;

function scrub(text) {
  return String(text).slice(0, MAX_CHARS).replace(EMAIL, '[email]').replace(URL, '[link]').replace(PHONE, '[number]').trim();
}

const isHangul = (c) => c >= '가' && c <= '힣';
function language(text) { return /[가-힣ㄱ-ㆎ]/.test(text) ? 'ko' : 'en'; }

const STOP_EN = new Set(['a', 'an', 'the', 'i', 'my', 'me', 'is', 'are', 'am', 'do', 'does', 'did', 'how', 'what', 'where', 'when',
  'why', 'can', 'could', 'should', 'would', 'to', 'of', 'in', 'on', 'for', 'it', 'this', 'that', 'and', 'or', 'with', 'be', 'you',
  'your', 'please', 'app', 'study', 'phone', 'keep', 'keeps', 'get', 'set', 'there', 'have', 'has', 'from', 'about', 'not', 'dont',
  "don't", "it's", 'its', 'at', 'so', 'if', 'up', 'need', 'want', 'help', 'find']);
const STOP_KO = new Set(['어떻', '떻게', '어디', '디서', '해요', '나요', '하나', '있나', '습니', '니다', '세요', '하면', '려면', '싶어',
  '는데', '해야', '야하', '하는', '는지', '인가', '가요', '까요', '에서', '으로', '있어', '어요', '되나', '되요', '돼요', '연구', '휴대', '대폰']);
const STOP_KO_WORDS = new Set(['앱', '앱이', '앱을', '앱은', '폰', '연구', '연구앱', '휴대폰', '핸드폰', '스마트폰']);

function stem(w) {
  if (w.length > 5 && w.endsWith('ing')) return w.slice(0, -3);
  if (w.length > 5 && w.endsWith('ed')) return w.slice(0, -2);
  if (w.length > 4 && w.endsWith('s')) return w.slice(0, -1);
  return w;
}

function tokens(text) {
  const out = new Set();
  for (const m of String(text).toLowerCase().matchAll(/[\p{L}\p{N}']+/gu)) {
    const w = m[0];
    if ([...w].some(isHangul)) {
      if (STOP_KO_WORDS.has(w)) continue;
      if (w.length <= 2) { if (w.length === 2 && !STOP_KO.has(w)) out.add(w); }
      else for (let i = 0; i + 2 <= w.length; i++) { const b = w.slice(i, i + 2); if (!STOP_KO.has(b)) out.add(b); }
    } else {
      if (w.length < 2 || STOP_EN.has(w)) continue;
      out.add(stem(w.endsWith("'s") ? w.slice(0, -2) : w));
    }
  }
  return out;
}

class Index {
  constructor(docs) {
    this.docs = docs;
    this.docTokens = new Map(docs.map((d) => [d.id,
      tokens([d.title_en, d.title_ko, d.text_en, d.text_ko, (d.keywords || []).join(' ')].join(' '))]));
  }
  search(question) {
    const q = tokens(question);
    if (q.size === 0) return [];
    return this.docs.map((d) => {
      const dt = this.docTokens.get(d.id);
      let hits = 0; for (const t of q) if (dt.has(t)) hits++;
      return { id: d.id, score: hits / q.size, hits };
    }).filter((m) => m.hits >= MIN_HITS && m.score >= MIN_COVERAGE).sort((a, b) => b.score - a.score).slice(0, 2);
  }
  get(id) { return this.docs.find((d) => d.id === id); }
}

/**
 * Checks 1–5 in the guide's order. Returns {pass:true, cleaned, matches} when the model may be
 * asked, else {pass:false, reason, topic}.
 */
function preModel(question, { mode, askedToday, index }) {
  const topic = personTopic(question);
  if (topic) return { pass: false, reason: `topic_${topic}`, topic };                       // 1
  if (askedToday > DAILY_LIMIT) return { pass: false, reason: 'daily_limit' };              // 2 (count includes this one)
  if (mode !== 'api' && mode !== 'self_hosted') return { pass: false, reason: 'mode_off' };  // 3
  const cleaned = scrub(question);                                                          // 4
  if (tokens(cleaned).size === 0) return { pass: false, reason: 'empty_question', cleaned };
  const matches = index.search(cleaned);                                                    // 5
  if (matches.length === 0) return { pass: false, reason: 'no_document', cleaned };
  return { pass: true, cleaned, matches };
}

/** Answers must never claim to change a setting (the assistant only talks). */
const CLAIMS_ACTION = /\b(i('ve| have)? (turned|switched|changed|enabled|disabled|restarted|fixed|updated))\b|(제가|저는).{0,10}(켰|껐|변경했|바꿨|설정했|재시작했)/i;

module.exports = { MAX_CHARS, DAILY_LIMIT, personTopic, scrub, language, tokens, Index, preModel, CLAIMS_ACTION };
