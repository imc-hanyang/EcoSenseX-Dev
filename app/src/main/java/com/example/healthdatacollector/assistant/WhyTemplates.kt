package com.example.healthdatacollector.assistant

/**
 * Tier 1: instant, offline "Why am I seeing this?" for every agent request, from the agent's
 * issue code (the `kind` passed to ParticipantRequests). Korean or English by phone language;
 * buttons stay English like the rest of the app. No network, no model.
 */
object WhyTemplates {
    data class Why(val stopped: String, val todo: String)

    private const val APP = "ANCHORDataCollector"

    private val EN = mapOf(
        "perm_location" to Why("Location access is off, so the study can't record where you move.",
            "Settings > Apps > $APP > Permissions > Location > Allow all the time. Tap Fix it to open the app's settings."),
        "perm_location_background" to Why("Location is allowed only while the app is open, so it stops when the app is in the background.",
            "Settings > Apps > $APP > Permissions > Location > choose Allow all the time."),
        "perm_activity" to Why("Physical activity access is off, so the study can't record your steps and activity.",
            "Settings > Apps > $APP > Permissions > Physical activity > Allow."),
        "perm_usage_access" to Why("Usage access is off, so the study can't record which kind of app is in use (only a code, never the app's name).",
            "Settings > Apps > Special access > Usage data access > $APP > On. Tap Fix it to go there."),
        "exemption" to Why("Your phone may put the study app to sleep to save battery, which stops recording.",
            "Allow background running: Settings > Apps > $APP > Battery > Unrestricted. Tap Fix it to allow it."),
        "service" to Why("The study app stopped and couldn't restart by itself, so nothing is being recorded right now.",
            "Open the app and tap Start if the main screen says Stopped."),
        "remind" to Why("The study app hasn't been opened for a while, and the phone may stop it soon.",
            "Opening the app once keeps it running. Nothing else is needed."),
        "general" to Why("The study app records phone sensor data in the background and sometimes asks you to turn a setting back on.",
            "If something looks wrong, ask a question below or contact the study team.")
    )

    private val KO = mapOf(
        "perm_location" to Why("위치 접근이 꺼져 있어 연구 앱이 이동 정보를 기록할 수 없습니다.",
            "설정 > 애플리케이션 > $APP > 권한 > 위치 > '항상 허용'을 선택하세요. Fix it을 누르면 앱 설정이 열립니다."),
        "perm_location_background" to Why("위치가 앱을 사용하는 동안에만 허용되어 있어, 앱이 백그라운드에 있으면 기록이 멈춥니다.",
            "설정 > 애플리케이션 > $APP > 권한 > 위치 > '항상 허용'을 선택하세요."),
        "perm_activity" to Why("신체 활동 접근이 꺼져 있어 걸음 수와 활동을 기록할 수 없습니다.",
            "설정 > 애플리케이션 > $APP > 권한 > 신체 활동 > 허용을 선택하세요."),
        "perm_usage_access" to Why("사용 정보 접근이 꺼져 있어 어떤 종류의 앱을 사용하는지 기록할 수 없습니다 (앱 이름이 아닌 코드만 기록).",
            "설정 > 애플리케이션 > 특별한 접근 > 사용 정보 접근 > $APP 켜기. Fix it을 누르면 바로 이동합니다."),
        "exemption" to Why("휴대폰이 배터리를 아끼려고 연구 앱을 절전 상태로 만들 수 있으며, 그러면 기록이 멈춥니다.",
            "백그라운드 실행을 허용하세요: 설정 > 애플리케이션 > $APP > 배터리 > '제한 없음'. Fix it을 눌러 허용할 수 있습니다."),
        "service" to Why("연구 앱이 멈췄고 스스로 다시 시작하지 못해 지금은 아무것도 기록되지 않습니다.",
            "앱을 열고 메인 화면에 Stopped가 표시되면 Start를 누르세요."),
        "remind" to Why("연구 앱을 한동안 열지 않아 휴대폰이 곧 앱을 멈출 수 있습니다.",
            "앱을 한 번 열기만 하면 계속 실행됩니다. 다른 조치는 필요 없습니다."),
        "general" to Why("연구 앱은 백그라운드에서 휴대폰 센서 데이터를 기록하며, 가끔 설정을 다시 켜 달라고 요청합니다.",
            "문제가 있어 보이면 아래에 질문하거나 연구팀에 연락하세요.")
    )

    fun known(issue: String?) = issue != null && issue in EN
    fun get(issue: String?, korean: Boolean): Why = (if (korean) KO else EN)[issue ?: "general"] ?: (if (korean) KO else EN).getValue("general")

    /** Short participant-language strings used on the help screen (buttons stay English). */
    fun handoff(korean: Boolean, reason: String): String = when {
        reason.startsWith("topic_") -> if (korean) "이 질문은 연구팀이 직접 답해 드립니다. KakaoTalk에서 연구팀과 대화하세요. 질문 요약이 복사되어 있어 채팅에 붙여 넣을 수 있습니다."
            else "The study team answers this kind of question in person. Chat with them on KakaoTalk; a summary of your question is copied so you can paste it in the chat."
        reason == "timeout" || reason == "listen_error" || reason.startsWith("model_") || reason == "server_error" ->
            if (korean) "지금은 자동 답변을 받을 수 없습니다. KakaoTalk에서 연구팀이 도와드립니다. 질문 요약이 복사되어 있어 채팅에 붙여 넣을 수 있습니다."
            else "An automatic answer isn't available right now. The study team will help you on KakaoTalk; a summary of your question is copied so you can paste it in the chat."
        reason == "no_document" || reason == "low_confidence" || reason == "empty_answer" ->
            if (korean) "이 질문은 연구팀이 더 정확하게 답해 드릴 수 있습니다. KakaoTalk에서 연구팀과 대화하세요. 질문 요약이 복사되어 있어 채팅에 붙여 넣을 수 있습니다."
            else "The study team can answer this one better. Chat with them on KakaoTalk; a summary of your question is copied so you can paste it in the chat."
        else -> if (korean) "자동 답변은 아직 준비 중입니다. KakaoTalk에서 연구팀이 도와드립니다. 질문 요약이 복사되어 있어 채팅에 붙여 넣을 수 있습니다."
            else "Automatic answers are not available yet. The study team will help you on KakaoTalk; a summary of your question is copied so you can paste it in the chat."
    }

    fun answerNote(korean: Boolean): String = if (korean) "AI가 연구 도움말 문서를 바탕으로 작성한 답변입니다. 설정은 직접 변경해야 합니다."
        else "AI answer based on the study's help documents. You change the settings yourself; the app never does."
    fun thanks(korean: Boolean): String = if (korean) "감사합니다!" else "Thanks for the feedback!"

    fun offer(korean: Boolean): String = if (korean) "아직 해결되지 않았나요? 도움을 받을 수 있습니다." else "Still stuck? Help is one tap away."
    fun askHint(korean: Boolean): String = if (korean) "질문을 입력하세요 (예: 배터리 절전 예외는 어디서 설정해요?)" else "Type your question (e.g. Where do I allow background running?)"
    fun noChannel(korean: Boolean): String = if (korean) "연구팀 KakaoTalk 링크가 아직 설정되지 않았습니다. 요약은 복사되었으니 연구팀에 직접 연락해 주세요."
        else "The study team's KakaoTalk link is not set yet. The summary is copied; please contact the study team directly."
    fun copied(korean: Boolean): String = if (korean) "요약이 복사되었습니다. 채팅에 붙여 넣으세요." else "Summary copied. Paste it in the chat."
}
