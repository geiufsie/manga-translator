package com.mangatranslator.util

object UiStrings {
    var isEnglish: Boolean = false

    fun s(vi: String, en: String) = if (isEnglish) en else vi

    // Toast / status
    val screenCaptureFail get() = s("Không thể khởi tạo chụp màn hình", "Cannot initialize screen capture")
    fun modelLoadFail(msg: String?) = s("Không thể tải model: $msg", "Cannot load model: $msg")
    val cancelled         get() = s("Đã huỷ", "Cancelled")
    val loadingModel      get() = s("Đang tải model...", "Loading model...")
    val loadingModelWait  get() = s("Đang tải model, vui lòng đợi...", "Loading model, please wait...")
    val settingsSaved     get() = s("Đã lưu cài đặt", "Settings saved")
    val relationsSaved    get() = s("Đã lưu quan hệ nhân vật", "Character relationships saved")
    val saved             get() = s("Đã lưu", "Saved")
    val errStr            get() = s("Lỗi", "Error")
    fun switchedTo(engine: String) = s("Chuyển sang $engine", "Switched to $engine")
    fun fanLoaded(series: String, chapter: String, count: Int) =
        s("Fan TL: $series ch.$chapter — $count câu ✓", "Fan TL: $series ch.$chapter — $count lines ✓")
    fun importError(msg: String?) = s("Lỗi import: $msg", "Import error: $msg")
    fun imported(series: String, chapter: String, count: Int) =
        s("Đã nhập $series ch.$chapter — $count câu ✓", "Imported $series ch.$chapter — $count lines ✓")
    fun error(msg: String?) = s("Lỗi: $msg", "Error: $msg")
    val selectFirst       get() = s("Chọn truyện và chương trước", "Select series and chapter first")
    val fillRequired      get() = s("Điền đầy đủ tên truyện và chương", "Please fill in series name and chapter")
    val keyEmpty          get() = s("Key không được để trống", "Key cannot be empty")
    fun keysAdded(n: Int, engine: String, total: Int) =
        s("Đã thêm $n key — tổng $total $engine keys", "Added $n key(s) — total $total $engine keys")
    fun keysDupeSkipped(n: Int) = s("$n key trùng, bỏ qua", "$n duplicate key(s) skipped")
    val noKeys            get() = s("Chưa có key nào", "No keys")
    fun keyCount(n: Int)  = s("$n key đã cấu hình", "$n key(s) configured")

    // Notification
    val notifDesc     get() = s("Dịch manga đang chạy", "Manga translation running")
    val notifContent  get() = s("Tap=Dịch trang  •  Tap×2=Chọn vùng  •  Giữ=VN",
                                "Tap=Translate  •  Tap×2=Select zone  •  Hold=VN")
    val notifQuick    get() = s("⚡ Nhanh", "⚡ Quick")
    val notifSettings get() = s("⚙ Cài đặt", "⚙ Settings")
    val notifStop     get() = s("✕ Tắt", "✕ Stop")

    // Tabs (4 fixed ergonomic thumb-zone tabs)
    val tabLabels get() = listOf(
        s("Dịch", "Translate"),
        s("Quét", "Scan"),
        s("Ngữ cảnh", "Context"),
        s("Hiển thị", "Display")
    )

    // shows the language you will switch TO when tapped
    val langToggle get() = if (isEnglish) "VI" else "EN"

    // Engine tab
    val engineSubs get() = listOf(
        s("free · 500 req/ngày",             "free · 500 req/day"),
        s("free · 1K req/ngày · 30 RPM",     "free · 1K req/day · 30 RPM"),
        s("Edge · 10K neurons/ngày",         "Edge · 10K neurons/day"),
        s("NVIDIA Build · miễn phí RPM",     "NVIDIA Build · free RPM"),
        s("miễn phí · hỗ trợ offline",      "free · offline capable"),
        s("100% offline · GPU ~2.7 GB",      "100% offline · GPU ~2.7 GB")
    )

    // Fan translation tab
    val notLoaded      get() = s("Chưa chọn", "Not selected")
    val noChapters     get() = s("Chưa có chương", "No chapters")
    fun chapterOf(series: String) = s("Chương — $series", "Chapter — $series")
    val noTranslations get() = s("Chưa có bản dịch nào.\nThêm file để bắt đầu.", "No translations yet.\nAdd a file to get started.")
    val seriesName     get() = s("Tên truyện", "Series")
    val addTransFile   get() = s("Thêm file bản dịch (.xlsx)", "Add translation file (.xlsx)")
    fun entryCount(n: Int) = s("$n câu", "$n lines")

    // Language tab
    val targetLangLabel get() = s("Ngôn ngữ đích", "Target language")
    val comicModeLabel  get() = s("Chế độ Comic", "Comic Mode")
    val comicModeDesc   get() = s("Đọc trái sang phải (LTR)", "Left to right reading (LTR)")
    val jpLabel         get() = "JP - ${s("Tiếng Nhật", "Japanese")}"
    val enLabel         get() = "EN - ${s("Tiếng Anh", "English")}"

    // Custom tab
    val tapContinue    get() = s("Chạm để dịch tiếp", "Tap to continue")
    val tapContinueSub get() = s("Nhấn vào bản dịch = xoá + dịch câu mới ngay", "Tap translation = delete + translate new line")
    val bubbleFontSec  get() = s("Font thoại", "Bubble font")
    val addFontPath    = "Add font: Android/data/com.mangatranslator/files/fonts/"
    val manageApiKeys  get() = s("Quản lý API Keys", "Manage API Keys")
    val adjustZone     get() = s("Điều chỉnh vùng", "Adjust zone")

    // Relationship tab
    val charSection  get() = s("NHÂN VẬT", "CHARACTERS")
    val relSection   get() = s("CÁCH XƯNG HÔ", "PRONOUNS / ADDRESS")
    val charNameHint get() = s("Tên nhân vật", "Character name")
    val relHint      get() = s("mối quan hệ", "relationship")
    val pronounHint  get() = s("đại từ", "pronoun")
    val isLabel      get() = s("là", "is")
    val withLabel    get() = s("của", "of")
    val selfLabel    get() = s("xưng là", "refers to self as")
    val callLabel    get() = s("  gọi là", "  calls")
    val saveBtn      get() = s("Lưu", "Save")
    val innerThoughtTitle get() = s("Xưng hô nội tâm", "Inner Thoughts")
    val innerThoughtDesc  get() = s("Đại từ khi nhân vật suy nghĩ trong đầu", "Pronouns when characters think to themselves")
    val innerThoughtHint  get() = s("VD: tôi - bà ấy / tôi - thằng bé", "E.g.: tôi - bà ấy / tôi - thằng bé")
    val innerThoughtLabel get() = s("Xưng hô nội tâm (suy nghĩ):", "Inner thought pronouns:")

    // Instruction generation (injected into AI prompt)
    val maleDesc          get() = s("NAM — có cặc/tinh hoàn; KHÔNG có lồn/vú/tử cung; KHÔNG thể mang thai", "MALE — has penis/cock/testicles; NO vagina/pussy/breasts/uterus; CANNOT get pregnant")
    val femaleDesc        get() = s("NỮ — có lồn/vú/tử cung; có thể mang thai/sinh con; KHÔNG có cặc/tinh hoàn", "FEMALE — has vagina/pussy/breasts/uterus; CAN get pregnant; NO penis/cock/testicles")
    val unknownGenderDesc get() = s(
        "giới tính chưa rõ — KHÔNG tự gán, KHÔNG thêm/bớt bộ phận sinh dục",
        "gender unclear — DO NOT assign, DO NOT add/remove genitals")
    val charsSection get() = s("Nhân vật:", "Characters:")
    val addrSection  get() = s("Cách xưng hô:", "Pronouns/address:")
    fun isRelOf(sStr: String, rel: String, tStr: String) =
        s("$sStr là $rel của $tStr", "$sStr is $rel of $tStr")
    fun selfPronounLine(selfP: String) = s("xưng \"$selfP\"", "self-address \"$selfP\"")
    fun callPronounLine(tStr: String, callP: String) = s("gọi $tStr là \"$callP\"", "calls $tStr \"$callP\"")

    // Preset templates (explicit Nam x Nữ opposite-gender pairs)
    val presets get() = listOf(
        s("mẹ-con",    "mother-child")        to Triple("F","M", listOf(s("mẹ","mother"),   s("mẹ","I"),      s("con","you"))),
        s("bố-con",    "father-child")        to Triple("M","F", listOf(s("bố","father"),   s("bố","I"),      s("con","you"))),
        s("bà-cháu",   "grandma-grandchild")  to Triple("F","M", listOf(s("bà","grandmother"), s("bà","I"),   s("cháu","you"))),
        s("ông-cháu",  "grandpa-grandchild")  to Triple("M","F", listOf(s("ông","grandfather"),s("ông","I"),  s("cháu","you"))),
        s("dì-cháu",   "aunt-niece")          to Triple("F","M", listOf(s("dì","aunt"),     s("dì","I"),      s("cháu","you"))),
        s("cô-cháu",   "aunt-nephew")         to Triple("F","M", listOf(s("cô","aunt"),     s("cô","I"),      s("cháu","you"))),
        s("chú-cháu",  "uncle-nephew")        to Triple("M","F", listOf(s("chú","uncle"),   s("chú","I"),     s("cháu","you"))),
        s("bác-cháu",  "uncle/aunt-nephew/niece") to Triple("F","M", listOf(s("bác","uncle/aunt"), s("bác","I"), s("cháu","you"))),
        s("anh-em",    "siblings (older bro)")to Triple("M","F", listOf(s("anh","brother"), s("anh","I"),     s("em","you"))),
        s("chị-em",    "siblings (older sis)")to Triple("F","M", listOf(s("chị","sister"),  s("chị","I"),     s("em","you"))),
        s("vợ-chồng",  "wife-husband")        to Triple("F","M", listOf(s("vợ","wife"),     s("em","I"),      s("anh","you"))),
        s("chồng-vợ",  "husband-wife")        to Triple("M","F", listOf(s("chồng","husband"),s("anh","I"),    s("em","you"))),
        s("người yêu", "lover")               to Triple("M","F", listOf(s("người yêu","lover"), s("anh","I"), s("em","you"))),
        s("người yêu (nam)", "lover (male)")  to Triple("M","F", listOf(s("người yêu","lover"), s("anh","I"), s("em","you"))),
        s("người yêu (nữ)", "lover (female)") to Triple("F","M", listOf(s("người yêu","lover"), s("em","I"),  s("anh","you"))),
        s("thầy-trò",  "teacher(m)-student")  to Triple("M","F", listOf(s("thầy","teacher"),s("thầy","I"),    s("em","you"))),
        s("cô-trò",    "teacher(f)-student")  to Triple("F","M", listOf(s("cô","teacher"),  s("cô","I"),      s("em","you"))),
        s("chủ-tớ",    "master-servant")      to Triple("M","F", listOf(s("chủ nhân","master"),s("ta","I"),   s("ngươi","you"))),
        s("bạn bè",    "friends")             to Triple("M","F", listOf(s("bạn","friend"),  s("tớ","I"),      s("cậu","you"))),
        s("kẻ thù",    "enemies")             to Triple("M","F", listOf(s("kẻ thù","enemy"),s("tao","I"),     s("mày","you"))),
        s("người lạ",  "stranger")            to Triple("M","F", listOf(s("người lạ","stranger"),s("tôi","I"),s("bạn","you")))
    )

    // Fan import dialog
    val addFanTitle  get() = s("Thêm fan translation", "Add fan translation")
    val chapterLabel get() = s("Chương", "Chapter")
    val cancelBtn    get() = s("Huỷ", "Cancel")
    val importBtn    get() = s("Nhập", "Import")

    // API key management
    val notSet      get() = s("Chưa cài", "Not set")
    val noKeysAdd   get() = s("Chưa có key nào. Nhấn (+) để thêm.", "No keys yet. Press (+) to add.")
    val geminiDesc  get() = s(
        "Mỗi key miễn phí: 500 req/ngày\n≥2 key + ≥6 bubble → chia batch song song (nhanh hơn)\nNhiều key = luân phiên khi bị rate limit (429)",
        "Each free key: 500 req/day\n≥2 keys + ≥6 bubbles → parallel batching (faster)\nMultiple keys = rotation on rate limit (429)")
    val cloudflareDesc get() = s(
        "Cloudflare Workers AI (dash.cloudflare.com)\nModel tối ưu dịch: Gemma 4 26B A4B / Qwen 3 30B / Llama 3.3 70B\nNhập Account ID ở trên hoặc dán key dạng accountId:apiToken",
        "Cloudflare Workers AI (dash.cloudflare.com)\nOptimal models: Gemma 4 26B A4B / Qwen 3 30B / Llama 3.3 70B\nSet Account ID above or paste key as accountId:apiToken")
    val nvidiaNimDesc  get() = s(
        "NVIDIA NIM (build.nvidia.com · nvapi-...)\nModel tối ưu dịch: Gemma 4 31B / Qwen 3.5 122B / DeepSeek V3.2\nMiễn phí test & inference tốc độ cao",
        "NVIDIA NIM (build.nvidia.com · nvapi-...)\nOptimal models: Gemma 4 31B / Qwen 3.5 122B / DeepSeek V3.2\nFree tier & high-speed inference")
    val groqDesc       get() = s(
        "Miễn phí. 14400 req/ngày · 30 RPM\nNhiều key → luân phiên khi bị rate limit (429)",
        "Free. 14400 req/day · 30 RPM\nMultiple keys → rotation on rate limit (429)")
    val googleDesc     get() = s(
        "Miễn phí · không cần key\nHỗ trợ offline — tải model lần đầu (~40MB) khi có mạng, sau đó dùng được offline",
        "Free · no key required\nOffline capable — downloads model once (~40MB) when online, works offline after")
    val enterKeys      get() = s("Nhập key(s) — mỗi dòng một key", "Enter key(s) — one per line")
    val deleteBtn      get() = s("Xoá", "Delete")
    val addBtn         get() = s("+ Thêm", "+ Add")
    val saveKeyBtn     get() = s("Lưu", "Save")

    // Tile service
    val tileRunning     get() = s("Đang chạy", "Running")
    val tileTapToEnable get() = s("Nhấn để bật", "Tap to enable")

    // MainActivity
    val apiKeyEmptyError  get() = s("API key không được để trống", "API key cannot be empty")
    val skipBtn           get() = s("Bỏ qua", "Skip")
    val overlayPermNeeded get() = s("Cần quyền hiển thị trên ứng dụng khác", "Overlay permission required")
    val screenCapNeeded   get() = s("Cần quyền chụp màn hình", "Screen capture permission required")

    // FanTranslationManager error messages
    val fanSeriesRequired get() = s("Tên truyện và chương không được để trống", "Series name and chapter cannot be empty")
    val fanFileInvalid    get() = s(
        "File không có dữ liệu hợp lệ (cột A=raw, cột B=bản dịch)",
        "File has no valid data (column A=raw, column B=translation)")
}
