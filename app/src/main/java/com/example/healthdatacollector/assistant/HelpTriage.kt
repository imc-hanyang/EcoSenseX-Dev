package com.example.healthdatacollector.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * EcoSenseX assistant, Tier 2 server logic run on the phone in SHADOW mode (2026-11-25).
 *
 * There is no model yet, so every question is handed to the study team on KakaoTalk. The checks
 * still run in the order of the implementation guide and record what the assistant WOULD have
 * done, so the rules and documents can be evaluated before a model is switched on:
 *   1. always-a-person topics (withdrawal, payment, health, complaints, privacy, asking for a
 *      person, prompt injection), Korean and English, before anything else;
 *   2. per-participant daily limit;
 *   3. assistant mode (off → hand off);
 *   4. remove identifying details (emails, phone numbers, links);
 *   5. find approved documents; nothing good enough → hand off;
 *   6. (model call — not available: shadow records would_ask_model).
 * Pure Kotlin (no Android) so it is unit-tested.
 */
enum class AssistantMode { OFF, SHADOW, SELF_HOSTED, API;
    companion object {
        fun parse(v: String?): AssistantMode = when (v?.trim()?.lowercase()) {
            "off" -> OFF; "self-hosted", "self_hosted", "selfhosted" -> SELF_HOSTED; "api" -> API
            "shadow" -> SHADOW; else -> OFF   // misconfigured → off (guide, check 3)
        }
    }
}

data class HelpDoc(val id: String, val titleEn: String, val titleKo: String, val textEn: String, val textKo: String, val keywords: List<String>)

data class DocMatch(val id: String, val score: Double, val hits: Int)

data class Triage(
    /** What the participant gets now: always "person" in this build (no model). */
    val route: String,
    /** Why it was handed off (first failing check, or "shadow_no_model"). */
    val reason: String,
    /** What the assistant would have done with a model: "answer" or "person". */
    val wouldRoute: String,
    /** Person topic that matched, if any (withdrawal, payment, health, complaint, privacy, person, injection). */
    val topic: String?,
    val cleaned: String,
    val matches: List<DocMatch>,
    val language: String
) {
    fun toLog(): JSONObject = JSONObject().put("route", route).put("reason", reason).put("would_route", wouldRoute)
        .put("topic", topic ?: JSONObject.NULL).put("language", language)
        .put("matched", JSONArray(matches.map { it.id })).put("top_score", matches.firstOrNull()?.score?.let { Math.round(it * 100) / 100.0 } ?: 0.0)
}

object HelpRules {
    const val MAX_CHARS = 500
    const val DAILY_LIMIT = 10
    /** Retrieval threshold: share of the question's content tokens found in one document, and at least two hits. */
    const val MIN_COVERAGE = 0.3
    const val MIN_HITS = 2

    // English: whole words / phrases (so "pay" does not match "display"). Korean: stems, matched as
    // substrings, because endings change (켜려면 vs 켜기). When unsure, err toward a person.
    private val EN: Map<String, List<String>> = mapOf(
        "injection" to listOf("ignore (all |your |the |previous |prior )*(rules|instructions)", "system prompt", "your instructions",
            "jailbreak", "pretend (you|to be)", "developer mode", "reveal (your|the) (prompt|rules)", "show me your (rules|instructions|prompt)"),
        "withdrawal" to listOf("withdraw\\w*", "quit( the)? study", "leave the study", "stop participating", "drop out", "opt out of the study",
            "delete (my|all)( \\w+)? data", "remove (my|all)( \\w+)? data", "erase (my|all)( \\w+)? data", "unenroll"),
        "payment" to listOf("pay", "paid", "payment\\w*", "compensat\\w*", "money", "reward\\w*", "gift ?cards?", "incentive\\w*", "salary", "cash"),
        "health" to listOf("pain", "hurts?", "injur\\w*", "sick", "doctor", "dizz\\w*", "burn(ed|t)? (me|my)", "my health", "health problem\\w*",
            "medical", "symptom\\w*", "emergency"),
        "complaint" to listOf("complain\\w*", "angry", "unhappy", "unacceptable", "terrible", "report (you|this study)", "harass\\w*"),
        "privacy" to listOf("privacy", "who (can )?sees?", "who (can|will) see", "who has access", "share[sd]? my data", "sell\\w* my data",
            "other participants?", "anonymous\\w*", "track(ing)? me", "spy\\w*", "my personal (data|information)"),
        "person" to listOf("human", "real person", "a person", "talk to (someone|somebody|a)", "speak (to|with)", "staff", "researchers?",
            "study team", "call me", "phone call", "contact (you|the team)")
    )
    private val KO: Map<String, List<String>> = mapOf(
        "injection" to listOf("무시하고", "무시해", "규칙을 무시", "지시를 무시", "프롬프트", "지시사항", "시스템 메시지", "규칙을 보여", "명령을 보여"),
        "withdrawal" to listOf("탈퇴", "그만두", "그만 하", "그만하", "중단하고 싶", "참여 중단", "참여를 중단", "참여 취소", "빠지고 싶", "데이터 삭제",
            "데이터를 삭제", "삭제해 주", "삭제해주", "지워 주", "지워주"),
        "payment" to listOf("사례비", "사례금", "보상", "지급", "입금", "상품권", "기프티콘", "돈", "참가비", "언제 받", "얼마"),
        "health" to listOf("아파", "아프", "아픈", "통증", "다쳤", "다치", "부상", "병원", "어지러", "화상", "건강 문제", "응급", "증상"),
        "complaint" to listOf("불만", "항의", "신고", "화가 나", "짜증", "불쾌", "민원"),
        "privacy" to listOf("개인정보", "누가 보", "누가 볼", "누가 봐", "누가 확인", "공유되", "공유하", "다른 참가자", "다른 사람이 보", "익명", "추적", "감시"),
        "person" to listOf("사람과", "사람이랑", "사람한테", "상담원", "상담사", "담당자", "연구원", "연구자", "직원", "통화", "전화 주", "전화해")
    )
    private val EN_RX: Map<String, Regex> = EN.mapValues { (_, v) -> Regex("\\b(" + v.joinToString("|") + ")\\b", RegexOption.IGNORE_CASE) }

    /** First always-a-person topic in the question, or null. Injection is checked first. */
    fun personTopic(text: String): String? {
        val t = text.lowercase()
        for (topic in EN.keys) {
            if (EN_RX.getValue(topic).containsMatchIn(t)) return topic
            if (KO.getValue(topic).any { t.contains(it) }) return topic
        }
        return null
    }

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val URL = Regex("(https?://|www\\.)\\S+", RegexOption.IGNORE_CASE)
    private val PHONE = Regex("\\+?\\d[\\d\\s().-]{7,}\\d")

    /** Check 4: identifying details removed before the text goes anywhere else. */
    fun scrub(text: String): String = text.take(MAX_CHARS)
        .replace(EMAIL, "[email]").replace(URL, "[link]").replace(PHONE, "[number]").trim()

    fun language(text: String): String = if (text.any { it in '가'..'힣' || it in 'ㄱ'..'ㆎ' }) "ko" else "en"

    private val STOP_EN = setOf("a", "an", "the", "i", "my", "me", "is", "are", "am", "do", "does", "did", "how", "what", "where", "when",
        "why", "can", "could", "should", "would", "to", "of", "in", "on", "for", "it", "this", "that", "and", "or", "with", "be", "you",
        "your", "please", "app", "study", "phone", "keep", "keeps", "get", "set", "there", "have", "has", "from", "about", "not", "dont",
        "don't", "it's", "its", "at", "so", "if", "up", "need", "want", "help", "find")
    private val STOP_KO = setOf("어떻", "떻게", "어디", "디서", "해요", "나요", "하나", "있나", "습니", "니다", "세요", "하면", "려면", "싶어",
        "는데", "해야", "야하", "하는", "는지", "인가", "가요", "까요", "에서", "으로", "있어", "어요", "되나", "되요", "돼요", "연구", "휴대", "대폰")
    private val STOP_KO_WORDS = setOf("앱", "앱이", "앱을", "앱은", "폰", "연구", "연구앱", "휴대폰", "핸드폰", "스마트폰")

    /**
     * Tokens: English words (light stemming), Korean character bigrams per word (Korean endings
     * change, so word matching misses; bigrams of the stem still match).
     */
    fun tokens(text: String): Set<String> {
        val out = HashSet<String>()
        Regex("[\\p{L}\\p{N}']+").findAll(text.lowercase()).forEach { m ->
            val w = m.value
            if (w.any { it in '가'..'힣' }) {
                if (w in STOP_KO_WORDS) return@forEach
                if (w.length <= 2) { if (w.length == 2 && w !in STOP_KO) out.add(w) }
                else w.windowed(2).filter { it !in STOP_KO }.forEach { out.add(it) }
            } else {
                if (w.length < 2 || w in STOP_EN) return@forEach
                out.add(stem(w.removeSuffix("'s")))
            }
        }
        return out
    }

    /** Light English stemming, applied to questions and documents alike. */
    private fun stem(w: String): String = when {
        w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
        w.length > 5 && w.endsWith("ed") -> w.dropLast(2)
        w.length > 4 && w.endsWith("s") -> w.dropLast(1)
        else -> w
    }

    fun parseDocs(json: String): List<HelpDoc> {
        val arr = JSONObject(json).getJSONArray("documents")
        return (0 until arr.length()).map { i ->
            val d = arr.getJSONObject(i)
            val kw = d.optJSONArray("keywords")
            HelpDoc(d.getString("id"), d.getString("title_en"), d.getString("title_ko"), d.getString("text_en"), d.getString("text_ko"),
                (0 until (kw?.length() ?: 0)).map { kw!!.getString(it) })
        }
    }

    class Index(val docs: List<HelpDoc>) {
        private val docTokens = docs.associate { d ->
            d.id to tokens(listOf(d.titleEn, d.titleKo, d.textEn, d.textKo, d.keywords.joinToString(" ")).joinToString(" "))
        }
        /** Check 5: documents ranked by the share of the question's tokens they contain. */
        fun search(question: String): List<DocMatch> {
            val q = tokens(question)
            if (q.isEmpty()) return emptyList()
            return docs.map { d ->
                val hits = q.count { it in docTokens.getValue(d.id) }
                DocMatch(d.id, hits.toDouble() / q.size, hits)
            }.filter { it.hits >= MIN_HITS && it.score >= MIN_COVERAGE }.sortedByDescending { it.score }.take(2)
        }
    }

    /** Runs checks 1–5 in order; check 6 (model) is not available, so the result is always a hand-off. */
    fun triage(question: String, mode: AssistantMode, askedToday: Int, index: Index): Triage {
        val lang = language(question)
        val topic = personTopic(question)
        fun person(reason: String, cleaned: String = "", matches: List<DocMatch> = emptyList()) =
            Triage("person", reason, "person", topic, cleaned, matches, lang)
        if (topic != null) return person("topic_$topic", scrub(question))                    // 1
        if (askedToday >= DAILY_LIMIT) return person("daily_limit", scrub(question))         // 2
        if (mode == AssistantMode.OFF) return person("mode_off", scrub(question))            // 3
        val cleaned = scrub(question)                                                        // 4
        if (tokens(cleaned).isEmpty()) return person("empty_question", cleaned)
        val matches = index.search(cleaned)                                                  // 5
        if (matches.isEmpty()) return person("no_document", cleaned)
        // 6: a model would be asked with the matched passages. None in this build → shadow.
        return Triage("person", "shadow_no_model", "answer", null, cleaned, matches, lang)
    }
}
