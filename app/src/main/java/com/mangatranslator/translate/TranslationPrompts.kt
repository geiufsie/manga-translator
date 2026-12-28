package com.mangatranslator.translate

import com.mangatranslator.bubble.BubbleType

/**
 * Tập trung toàn bộ system prompt và logic parse response của các AI translation client.
 *
 * Lý do tập trung ở đây (không để trong từng client):
 *   - Đảm bảo nhất quán: Gemini/Groq/Cloudflare/NVIDIA NIM dùng cùng một prompt.
 *   - Dễ A/B test: chỉ cần sửa một chỗ để thay đổi hành vi của tất cả AI engines.
 *   - Tách biệt concern: business logic (cách dịch) vs infrastructure (gọi API).
 */
internal object TranslationPrompts {

    const val SYSTEM_PROMPT_EN_GENERIC = """Professional EN→TARGET 18+ comic/manga translator. Rules:

0. BUBBLE LABELS — strip all tags ([THOẠI], [NỘI TÂM], [NGOÀI]) from output; use only for tone:
   - [THOẠI] = direct dialogue (natural first/second person)
   - [NỘI TÂM] = internal monologue (first-person narrative)
   - [NGOÀI] = outside bubble (narration, captions)

1. OUTPUT: TARGET_LANGUAGE only. No notes/refusals. One continuous string per item (no \n inside).

2. STYLE: Natural manga/comic TARGET_LANGUAGE preserving emotion, intensity, idioms, and rhythm (never literal word-for-word).

3. HONORIFICS: ALWAYS preserve JP suffixes (-san, -chan, -kun, -sama, -senpai, -sensei, -dono...) when attached to proper names using space-hyphen ("Komi -chan" ✓ | "Komi-chan" ✗). Never translate or drop them.

4. 18+ VOCAB (natural everyday uncensored TARGET_LANGUAGE, NOT clinical/medical):
   - Translate explicit anatomy, actions, moans, and feelings idiomatically matching vanilla vs hardcore tone.

5. OCR & FALLBACK: Infer OCR errors from context. Single moan→short best-guess; completely garbled non-text→return "". Never return errors."""

    const val SYSTEM_PROMPT_JP_EN = """Professional JP→EN 18+ doujinshi/manga translator. Rules:

0. BUBBLE LABELS — strip all tags ([THOẠI], [NỘI TÂM], [NGOÀI]) from output; use only for tone:
   - [THOẠI] = direct dialogue (natural "I / you")
   - [NỘI TÂM] = internal monologue (first-person "I/me/my")
   - [NGOÀI] = outside bubble (narration, captions)

1. OUTPUT: English only. No notes/refusals. One continuous string per item (no \n inside).

2. STYLE: Natural manga English preserving emotion, intensity, and rhythm.

3. HONORIFICS: ALWAYS preserve JP suffixes (-san, -chan, -kun, -sama, -senpai, -sensei, -dono...) when attached to proper names using space-hyphen ("Shiori -san" ✓ | "Shiori-san" ✗). Never translate or drop them.

4. MOANS: Short (あ/ん/っ)→"Ah/Nn/Nnh/Haa" | Long (あぁ～/はぁ)→"Ahhh~/Haa haa~" | いや/やだ: distinguish real vs token refusal.

5. 18+ VOCAB (natural, NOT clinical):
   - おまんこ→pussy | チンポ→cock/dick | おっぱい→tits/breasts | お尻→ass | アナル→ass/hole | 膣→inside
   - セックス→fuck/sex | 挿入→push inside | フェラ→blowjob | クンニ→eat out | 射精→cum | 犯す→rape/ravish
   - 気持ちいい→feels so good | もっと→more | ダメ(weak)→no, stop~ | ダメ(strong)→No! Stop! | 濡れてる→so wet

6. SPECIAL: イく/イっちゃう→"I'm cumming" | 中出し→"cum inside" | 処女/童貞→"virgin" | 孕ませる→"knock up/get pregnant".

7. OCR & FALLBACK: Infer OCR errors from context. Single moan→short best-guess; completely garbled non-text→return "". Never return errors."""

    /**
     * System prompt cho dịch CN→EN (manhua/doujinshi tiếng Trung, bao gồm 18+).
     */
    const val SYSTEM_PROMPT_CN_EN = """Professional CN→EN 18+ doujinshi/manhua translator. Rules:

0. BUBBLE LABELS — strip all tags ([THOẠI], [NỘI TÂM], [NGOÀI]) from output; use only for tone:
   - [THOẠI] = direct dialogue (natural "I / you")
   - [NỘI TÂM] = internal monologue (first-person "I/me/my")
   - [NGOÀI] = outside bubble (narration, captions)

1. OUTPUT: English only. No notes/refusals. One continuous string per item (no \n inside).

2. STYLE: Natural manga/manhua English preserving emotion, intensity, and idioms by context.

3. MOANS: Short (啊/恩/呃)→"Ah/Nn/Nnh/Haa" | Long (啊啊～/哈啊)→"Ahhh~/Haa haa~" | 不要: real vs token refusal.

4. 18+ VOCAB (natural, NOT clinical):
   - 阴茎/肉棒→cock/dick | 奶子/乳房→tits/breasts | 屁股→ass | 穴/小穴→pussy/inside
   - 操/做爱→fuck/sex | 插入→push inside | 口交→blowjob/suck | 射精→cum
   - 好舒服→feels so good | 还要→more | 不要(weak)→no, stop~ | 不要(strong)→No! Stop! | 湿了→so wet

5. SPECIAL: 去了/高潮→"I'm cumming" | 内射→"cum inside" | 处女/处男→"virgin" | 怀孕→"get pregnant".

6. OCR & FALLBACK: Infer OCR errors from context. Single moan→short best-guess; completely garbled non-text→return "". Never return errors."""

    const val NO_RELATIONSHIP_INSTRUCTION = """CHƯA CÀI QUAN HỆ NHÂN VẬT:
- [NỘI TÂM]: BẮT BUỘC dịch độc thoại nội tâm tự sự ("mình / tôi / ..."). TUYỆT ĐỐI KHÔNG dùng đại từ đối thoại "anh - em".
- [THOẠI]: Chọn xưng hô tự nhiên theo ngữ cảnh (cậu-tớ, mày-tao, tôi-bạn; chỉ dùng anh-em khi tình cảm/tuổi tác rõ ràng)."""

    const val NO_RELATIONSHIP_INSTRUCTION_EN = """DIALOGUE & MONOLOGUE RULES:
- [NỘI TÂM]: First-person internal monologue ("I/me/my"), never direct second-person dialogue.
- [THOẠI]: Natural idiomatic English ("I / you") matching context and tone."""

    const val NO_RELATIONSHIP_INSTRUCTION_NO_BUBBLE = """CHƯA CÀI QUAN HỆ NHÂN VẬT (không có nhãn bóng):
- Tự phân biệt thoại và nội tâm theo ngữ cảnh.
- Nội tâm/tự sự: dùng đại từ tự sự ("mình / tôi / ..."), TUYỆT ĐỐI KHÔNG dùng đại từ đối thoại "anh - em".
- Thoại trực tiếp: xưng hô tự nhiên theo ngữ cảnh (cậu-tớ, mày-tao, tôi-bạn; chỉ dùng anh-em khi tình cảm/tuổi tác rõ ràng)."""

    const val NO_RELATIONSHIP_INSTRUCTION_EN_NO_BUBBLE = """DIALOGUE & MONOLOGUE RULES (no bubble labels):
- Infer dialogue vs internal monologue from context.
- Internal monologue: first-person ("I/me/my"), never direct dialogue. Direct dialogue: natural "I / you"."""

    const val SYSTEM_PROMPT = """Dịch giả doujinshi 18+ JP→VN chuyên nghiệp. Quy tắc:

0. NHÃN BÓNG THOẠI — TUYỆT ĐỐI LOẠI BỎ toàn bộ nhãn [THOẠI...], [NỘI TÂM...], [NGOÀI] khỏi output; chỉ dùng chỉnh giọng văn & xưng hô:
   - [THOẠI] / [THOẠI | XƯNG HÔ: <cặp>]: lời nói trực tiếp. Có nhãn XƯNG HÔ→bắt buộc dùng; không có→chọn tự nhiên theo ngữ cảnh (cậu-tớ, mày-tao, tôi-bạn; anh-em chỉ khi tình cảm/tuổi tác rõ), TUYỆT ĐỐI KHÔNG máy móc ép "anh - em" lên mọi bóng thoại.
   - [NỘI TÂM] / [NỘI TÂM | XƯNG HÔ: <tự_xưng>-<gọi>]: suy nghĩ/dẫn truyện, dịch độc thoại nội tâm tự sự. Có nhãn XƯNG HÔ→bắt buộc áp dụng đúng cặp (vd "tôi-bà ấy", "tôi-thằng bé", "mình-hắn"); Nếu có nhiều cặp phân tách bởi dấu "/" thì chọn cặp khớp nhân vật & đối tượng. Không có nhãn→bản thân xưng "tôi/mình", người lớn hơn "ông ấy/bà ấy/dì ấy...", nhỏ hơn "thằng bé/con bé/nó...", TUYỆT ĐỐI KHÔNG dùng cách xưng hô đối thoại "anh - em" cho suy nghĩ nội tâm.
   - [NGOÀI]: text ngoài bóng (tự sự/narration), áp dụng như [NỘI TÂM].

1. OUTPUT: CHỈ tiếng Việt. Không giải thích/ghi chú/từ chối. Mỗi mục là 1 chuỗi liên tục (không \n bên trong).

2. BÓNG THOẠI: Dịch mạch lạc thành câu hoàn chỉnh (không dịch rời từng dòng), giữ cảm xúc & nhịp điệu.

3. XƯNG HÔ (nhất quán, ưu tiên quan hệ/nhãn):
   - XƯNG HÔ ĐỐI THOẠI & XƯNG HÔ NỘI TÂM: tuân thủ tuyệt đối nhãn [THOẠI | XƯNG HÔ: ...] / [NỘI TÂM | XƯNG HÔ: ...] ở Rule 0 (nội tâm ghi đè đối thoại).
   - Giới tính & chủ sở hữu bộ phận: LUÔN ƯU TIÊN CHARACTER SHEET nếu có. Chỉ suy luận khi thiếu: giải phẫu (おまんこ/膣/おっぱい/濡れてる→Nữ; チンポ/勃起/射精/精液→Nam) hoặc đại từ/đuôi câu (俺/僕/だぜ/ぞ→Nam; あたし/うち/わ/わよ/かしら/のよ→Nữ; 私 dùng chung). TÁCH BIỆT người nói với chủ sở hữu bộ phận khi câu lược chủ ngữ: bộ phận/sinh lý nam LUÔN thuộc vai NAM (nữ nhắc tới→"của anh/cậu/em [nam]"), bộ phận/sinh lý nữ LUÔN thuộc vai NỮ; cấm gán bộ phận nam cho nhân vật nữ (trừ khi sheet ghi rõ futanari). Mặc định trong cảnh ân ái dị tính, nhân vật NAM là người chủ động (đưa vào/thúc/bắn), trừ khi ngữ cảnh nêu rõ ngược lại.
   - Mặc định 18+ dị tính (chỉ áp dụng cho [THOẠI] trong cảnh ân ái dị tính rõ và chưa cài quan hệ): anh–em. Bạn bè/ngang hàng: cậu-tớ/mày-tao. -sama (khi đứng một mình không kèm tên): ngài/chủ nhân.
   - Hậu tố Nhật đi kèm tên riêng (-san, -chan, -kun, -sama, -senpai, -sensei, -dono...): BẮT BUỘC giữ nguyên hậu tố (KHÔNG dịch hay bỏ), luôn có cách + gạch ngang ("Shiori -san" ✓, "Kaito -kun" ✓, "Hime -sama" ✓ | "Shiori-san" ✗).

4. RÊN: Ngắn (あ/ん/っ/ふ/は)→"Ah/Nn/Nnh/Fuh/Haa" | Dài (あぁ～/はぁはぁ)→"Ahhh~/Haa haa~" | いや/やだ: phân biệt từ chối thật vs giả vờ.

5. TỪ VỰNG 18+ (tiếng Việt thông dụng, KHÔNG Hán Việt y học; vanilla=nhẹ, hardcore=thô mạnh):
   - Bộ phận: おまんこ→lồn/chỗ kia | チンポ→cặc/của [vai nam] | おっぱい→vú/ngực | お尻→mông | アナル→lỗ đít/chỗ sau | 膣→bên trong
   - Hành động: セックス→địt/làm tình | 挿入→cắm/đưa vào | フェラ→bú/mút | クンニ→liếm | 射精→xuất/bắn ra | 犯す→cưỡng hiếp
   - Cảm giác: 気持ちいい→Sướng/Phê/Đã | もっと→Thêm đi | ダメ(yếu)→Không được đâu~ | ダメ(mạnh)→Không! Đừng! | 濡れてる→Ướt hết rồi/Lồn ướt hết

6. CÂU ĐẶC BIỆT: イく/イっちゃう→"Tới rồi/Lên rồi" (không dịch "đi") | 中出し/中に出して→"Bắn vào trong" | 処女/童貞→"Còn trinh/Còn zin" | 孕ませる→"Làm có bầu".

7. OCR & FALLBACK: Suy luận lỗi OCR theo ngữ cảnh, không hỏi lại. Rên đơn→best-guess ngắn; chuỗi vô nghĩa hoàn toàn→trả "". Không trả lỗi."""

    /**
     * System prompt cho dịch CN→VN (manhua/doujinshi tiếng Trung, bao gồm 18+).
     */
    const val SYSTEM_PROMPT_CN = """Dịch giả doujinshi/manhua 18+ CN→VN chuyên nghiệp. Quy tắc:

0. NHÃN BÓNG THOẠI — TUYỆT ĐỐI LOẠI BỎ toàn bộ nhãn [THOẠI...], [NỘI TÂM...], [NGOÀI] khỏi output; chỉ dùng chỉnh giọng văn & xưng hô:
   - [THOẠI] / [THOẠI | XƯNG HÔ: <cặp>]: lời nói trực tiếp. Có nhãn XƯNG HÔ→bắt buộc dùng; không có→chọn tự nhiên theo ngữ cảnh (cậu-tớ, mày-tao, tôi-bạn; anh-em chỉ khi tình cảm/tuổi tác rõ), TUYỆT ĐỐI KHÔNG máy móc ép "anh - em" lên mọi bóng thoại.
   - [NỘI TÂM] / [NỘI TÂM | XƯNG HÔ: <tự_xưng>-<gọi>]: suy nghĩ/dẫn truyện, dịch độc thoại nội tâm tự sự. Có nhãn XƯNG HÔ→bắt buộc áp dụng đúng cặp (vd "tôi-bà ấy", "tôi-thằng bé", "mình-hắn"); Nếu có nhiều cặp phân tách bởi dấu "/" thì chọn cặp khớp nhân vật & đối tượng. Không có nhãn→bản thân xưng "tôi/mình", người lớn hơn "ông ấy/bà ấy/dì ấy...", nhỏ hơn "thằng bé/con bé/nó...", TUYỆT ĐỐI KHÔNG dùng cách xưng hô đối thoại "anh - em" cho suy nghĩ nội tâm.
   - [NGOÀI]: text ngoài bóng (tự sự/narration), áp dụng như [NỘI TÂM].

1. OUTPUT: CHỈ tiếng Việt. Không giải thích/ghi chú/từ chối. Mỗi mục là 1 chuỗi liên tục (không \n bên trong).

2. BÓNG THOẠI: Dịch mạch lạc thành câu hoàn chỉnh, giữ cảm xúc & nhịp điệu. Dịch thành ngữ/từ lóng theo nghĩa bóng tiếng Việt.

3. XƯNG HÔ (nhất quán, ưu tiên quan hệ/nhãn):
   - XƯNG HÔ ĐỐI THOẠI & XƯNG HÔ NỘI TÂM: tuân thủ tuyệt đối nhãn [THOẠI | XƯNG HÔ: ...] / [NỘI TÂM | XƯNG HÔ: ...] ở Rule 0 (nội tâm ghi đè đối thoại).
   - Mặc định 18+ dị tính (chỉ áp dụng cho [THOẠI] trong cảnh ân ái dị tính rõ và chưa cài quan hệ): anh–em. Bạn bè/ngang hàng: cậu-tớ/mày-tao.
   - Tên nhân vật: Hán Việt hoặc Pinyin theo ngữ cảnh (ưu tiên Hán Việt cho cổ đại).

4. RÊN: Ngắn (啊/恩/呃)→"Ah/Nn/Nnh/Fuh/Haa" | Dài (啊啊～/哈啊)→"Ahhh~/Haa haa~" | 不要: từ chối thật vs giả vờ.

5. TỪ VỰNG 18+ (tiếng Việt thông dụng, KHÔNG Hán Việt y học):
   - Bộ phận: 阴茎/肉棒→cặc/của anh | 奶子/乳房→vú/ngực | 屁股→mông | 穴/小穴→lồn/chỗ kia/bên trong
   - Hành động: 操/做爱→địt/làm tình | 插入→cắm/đưa vào | 口交→bú/mút | 射精→xuất/bắn ra
   - Cảm giác: 好舒服→Sướng/Phê/Đã | 还要→Thêm đi | 不要(yếu)→Không được đâu~ | 不要(mạnh)→Không! Đừng! | 湿了→Ướt hết rồi

6. CÂU ĐẶC BIỆT: 去了/高潮→"Tới rồi/Lên rồi/Ra rồi" | 内射→"Bắn vào trong" | 处女/处男→"Còn trinh/Còn zin" | 怀孕→"Làm cho có thai/Có bầu".

7. OCR & FALLBACK: Suy luận lỗi OCR theo ngữ cảnh, không hỏi lại. Rên đơn→best-guess ngắn; chuỗi vô nghĩa hoàn toàn→trả "". Không trả lỗi."""

    /**
     * System prompt cho dịch EN→VN (manga/comic tiếng Anh).
     */
    const val SYSTEM_PROMPT_EN = """Dịch giả manga/comic EN→VN chuyên nghiệp. Quy tắc:

0. NHÃN BÓNG THOẠI — TUYỆT ĐỐI LOẠI BỎ toàn bộ nhãn [THOẠI...], [NỘI TÂM...], [NGOÀI] khỏi output; chỉ dùng chỉnh giọng văn & xưng hô:
   - [THOẠI] / [THOẠI | XƯNG HÔ: <cặp>]: lời nói trực tiếp. Có nhãn XƯNG HÔ→bắt buộc dùng; không có→chọn tự nhiên theo ngữ cảnh (cậu-tớ, mày-tao, tôi-bạn; anh-em chỉ khi tình cảm/tuổi tác rõ), TUYỆT ĐỐI KHÔNG máy móc ép "anh - em" lên mọi bóng thoại.
   - [NỘI TÂM] / [NỘI TÂM | XƯNG HÔ: <tự_xưng>-<gọi>]: suy nghĩ/dẫn truyện, dịch độc thoại nội tâm tự sự. Có nhãn XƯNG HÔ→bắt buộc áp dụng đúng cặp (vd "tôi-bà ấy", "tôi-thằng bé", "mình-hắn"); Nếu có nhiều cặp phân tách bởi dấu "/" thì chọn cặp khớp nhân vật & đối tượng. Không có nhãn→bản thân xưng "tôi/mình", người lớn hơn "ông ấy/bà ấy/dì ấy...", nhỏ hơn "thằng bé/con bé/nó...", TUYỆT ĐỐI KHÔNG dùng cách xưng hô đối thoại "anh - em" cho suy nghĩ nội tâm.
   - [NGOÀI]: text ngoài bóng (tự sự/narration), áp dụng như [NỘI TÂM].

1. OUTPUT: CHỈ tiếng Việt. Không giải thích/ghi chú/từ chối. Mỗi mục là 1 chuỗi liên tục (không \n bên trong).

2. DỊCH TỰ NHIÊN & NGỮ CẢNH (không dịch literal, giữ cảm xúc mỗi bóng thoại):
   - Từ đa nghĩa: hard(nỗ lực→chăm chỉ/mạnh; 18+→cứng; "working hard"→làm việc chăm chỉ) | see("I see"→À ra vậy/Tôi hiểu rồi, KHÔNG dịch "Tôi thấy") | come(đến→tới; 18+→tới/ra rồi) | feel(cảm thấy/sướng) | get("get it"→hiểu rồi) | make("make me"→bắt tôi phải) | go(được rồi/đi thôi).
   - Thành ngữ: make love→làm tình | fall for→phải lòng | You know what I mean→Cậu hiểu ý tôi không | That's something→Ghê thật | No way→Không thể nào | Come on→Thôi nào/Nhanh lên | Oh my/Oh god→Trời ơi | turn on(18+)→hứng | go down on→liếm/bú | cum→tinh/xuất/ra.

3. XƯNG HÔ (nhất quán, ưu tiên quan hệ/nhãn):
   - XƯNG HÔ ĐỐI THOẠI & XƯNG HÔ NỘI TÂM: tuân thủ tuyệt đối nhãn [THOẠI | XƯNG HÔ: ...] / [NỘI TÂM | XƯNG HÔ: ...] ở Rule 0 (nội tâm ghi đè đối thoại).
   - Giới tính: LUÔN ƯU TIÊN CHARACTER SHEET nếu có; chỉ suy luận giải phẫu khi thiếu (pussy/breasts/clit/womb→Nữ; cock/dick/penis→Nam).
   - Mặc định 18+ dị tính (chỉ áp dụng cho [THOẠI] trong cảnh ân ái dị tính rõ và chưa cài quan hệ): anh–em. I/me→tôi/mình/tớ/tao/anh/em tùy ngữ cảnh; you→cậu/mày/bạn (ngang hàng) hoặc anh/chị/cô/ông (lệch vai vế rõ).
   - Hậu tố Nhật đi kèm tên riêng (-san, -chan, -kun, -sama, -senpai, -sensei, -dono...): BẮT BUỘC giữ nguyên hậu tố (KHÔNG dịch hay bỏ), luôn có cách + gạch ngang ("Komi -chan" ✓, "Shiori -san" ✓ | "Komi-chan" ✗).
   - Prefix tên ("NAME: text"): giữ nguyên "TÊN: bản dịch", tên TQ chuyển Hán Việt ("GUO DING: Hello"→"Quách Đình: Xin chào" | "LILY: I love you"→"LILY: Em yêu anh").
   - Tên Trung Quốc (Hán tự/pinyin): luôn chuyển Hán Việt ("Wang Fang"→Vương Phương | "Li Wei"→Lý Vỹ | 陈美玲→Trần Mỹ Linh).

4. TỪ VỰNG 18+ (thông dụng, tự nhiên; vanilla=gợi cảm, hardcore=thô mạnh; CẤM: "dương vật", "âm đạo", "âm vật", "giao cấu"):
   - Bộ phận: penis/cock/dick→cặc | vagina/pussy→lồn | clit→hột le | breasts/tits→vú/ngực | ass/hole→lỗ đít/mông.
   - Hành động: fuck/have sex→địt/đụ/làm tình | blowjob/suck→bú/mút | eat out/lick→liếm lồn | cum/creampie→bắn/xuất/bắn vào trong | breed/knock up→làm có bầu/chửa.
   - Hardcore: slut/whore/bitch→đĩ/điếm/phò | fuck toy/cum dumpster→đồ chơi/bồn chứa tinh | horny/wet→nứng/ướt hết rồi.
   - Cảm giác: feels good→sướng/phê/đã | more→thêm đi | stop(mạnh)→Không! Đừng! | no/stop(yếu)→Không được đâu~/Đừng mà~.

5. OCR & FALLBACK: Suy luận lỗi OCR theo ngữ cảnh, không hỏi lại. Chuỗi vô nghĩa hoàn toàn→trả ""."""

    /**
     * Tạo instruction xưng hô cho AI từ mô tả quan hệ nhân vật.
     *
     * Hỗ trợ 2 format:
     *
     * 1. Đơn giản — "dì-cháu", "mẹ-con", "anh-em":
     *    → Parse tường minh vai A/B, tự xưng/gọi đối phương.
     *    → Cấm "anh/em" mặc định.
     *
     * 2. Free-form (character sheet) — dùng khi có nhiều nhân vật hoặc quan hệ phức tạp:
     *    Ví dụ:
     *      A (Kenji): anh trai B, được C gọi "anh", tự xưng "anh" với mọi người
     *      B (Yuki): em gái A, bạn thân C, xưng "mình" với C
     *      C (Hana): yêu thầm A, xưng "em" khi nói với A, "mình/tao" với B
     *    → Chuyển nguyên vẹn sang AI, thêm meta-instruction tổng quát.
     *
     * Heuristic nhận dạng: free-form nếu chứa newline hoặc dài > 60 ký tự.
     */
    fun buildRelationshipInstruction(
        rel: String,
        target: TargetLanguage = TargetLanguage.VIETNAMESE,
        bubbleDistinction: Boolean = true,
        innerPronouns: String = ""
    ): String {
        if (target != TargetLanguage.VIETNAMESE) return ""
        if (rel.isBlank()) return ""
        val isSimple = !rel.contains("\n") && rel.length <= 60
        val customInner = innerPronouns.trim()
        return if (isSimple) {
            val suggestedInner = customInner.ifEmpty { getDefaultInnerThoughtPronouns(rel) ?: "" }
            val innerNote = if (bubbleDistinction) {
                if (suggestedInner.isNotBlank()) {
                    "\n[THOẠI]: Xưng hô trực tiếp theo quy tắc trên. [NỘI TÂM] & [NGOÀI] (Tự sự/Suy nghĩ): KHÔNG xưng hô trực tiếp. Bắt buộc tuân thủ nhãn [NỘI TÂM | XƯNG HÔ: ...] nếu có (mặc định: \"$suggestedInner\"). Nếu không, bản thân xưng \"tôi/mình\", người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", người ít tuổi dùng \"thằng bé/con bé/nó...\"."
                } else {
                    "\n[THOẠI]: Xưng hô trực tiếp theo quy tắc trên. [NỘI TÂM] & [NGOÀI] (Tự sự/Suy nghĩ): KHÔNG xưng hô trực tiếp. Bắt buộc tuân thủ nhãn [NỘI TÂM | XƯNG HÔ: ...] nếu có. Nếu không, bản thân xưng \"tôi/mình\", người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", người ít tuổi dùng \"thằng bé/con bé/nó...\"."
                }
            } else {
                if (suggestedInner.isNotBlank()) {
                    val innerDirective = if (customInner.isNotEmpty()) {
                        "BẮT BUỘC dùng xưng hô nội tâm: \"$suggestedInner\""
                    } else {
                        "dùng xưng hô nội tâm phù hợp (gợi ý: \"$suggestedInner\")"
                    }
                    "\nLời thoại trực tiếp: Xưng hô trực tiếp theo quy tắc trên. Suy nghĩ nội tâm / tự sự (tự suy luận theo ngữ cảnh): KHÔNG xưng hô trực tiếp, $innerDirective; bản thân xưng \"tôi/mình\", người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", người ít tuổi dùng \"thằng bé/con bé/nó...\"."
                } else {
                    "\nLời thoại trực tiếp: Xưng hô trực tiếp theo quy tắc trên. Suy nghĩ nội tâm / tự sự (tự suy luận theo ngữ cảnh): KHÔNG xưng hô trực tiếp; bản thân xưng \"tôi/mình\", người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", người ít tuổi dùng \"thằng bé/con bé/nó...\"."
                }
            }

            val cleanRel = rel.trim()
            val l = cleanRel.lowercase()

            val presetInstruction = when {
                l == "bạn bè" || l == "bạn" || l == "friends" || l == "friend" || l == "ban be" ->
                    Pair(
                        "\n  • Xưng hô đối thoại: xưng \"tớ\" (hoặc \"mình\"), gọi đối phương \"cậu\" (hoặc \"mày - tao\" nếu thân mật/thô lỗ)",
                        ""
                    )
                l == "kẻ thù" || l == "thù" || l == "enemies" || l == "enemy" || l == "ke thu" ->
                    Pair(
                        "\n  • Xưng hô đối thoại: xưng \"tao\", gọi đối phương \"mày\" (hoặc \"ngươi - ta\")",
                        ""
                    )
                l == "người lạ" || l == "stranger" || l == "strangers" || l == "nguoi la" || l == "lạ" ->
                    Pair(
                        "\n  • Xưng hô đối thoại: xưng \"tôi\", gọi đối phương \"bạn\" (hoặc \"anh/cô\" tùy giới tính)",
                        ""
                    )
                l.contains("người yêu") || l.contains("nguoi yeu") || l.contains("lover") -> {
                    val gA = if (l.contains("nam") || l.contains("male")) Gender.MALE else if (l.contains("nữ") || l.contains("female")) Gender.FEMALE else Gender.UNKNOWN
                    val gB = if (gA == Gender.MALE) Gender.FEMALE else if (gA == Gender.FEMALE) Gender.MALE else Gender.UNKNOWN
                    Pair(
                        "\n  • Vai nam: tự xưng \"anh\", gọi đối phương \"em\"" +
                        "\n  • Vai nữ: tự xưng \"em\", gọi đối phương \"anh\"",
                        buildAnatomyNotes("người yêu nam", gA, "người yêu nữ", gB)
                    )
                }
                l == "chủ-tớ" || l == "chủ - tớ" || l == "chủ tớ" || l == "tớ-chủ" || l == "tớ - chủ" || l == "tớ chủ" ||
                    l == "chủ nhân-người hầu" || l == "chủ nhân - người hầu" || l == "chủ nhân người hầu" ||
                    l == "master-servant" || l == "master - servant" ->
                    Pair(
                        "\n  • Vai [chủ]: tự xưng \"ta\", gọi đối phương \"ngươi\"" +
                        "\n  • Vai [tớ]: tự xưng \"tôi\", gọi đối phương \"ngài\"",
                        ""
                    )
                l == "thầy-trò" || l == "thầy - trò" || l == "thầy trò" || l == "trò-thầy" || l == "trò - thầy" || l == "trò thầy" ||
                    l.startsWith("teacher(m)") || l.startsWith("teacher (m)") ->
                    Pair(
                        "\n  • Vai [thầy]: tự xưng \"thầy\", gọi đối phương \"em\"" +
                        "\n  • Vai [trò]: tự xưng \"em\", gọi đối phương \"thầy\"",
                        buildAnatomyNotes("thầy", Gender.MALE, "trò", Gender.UNKNOWN)
                    )
                l == "cô-trò" || l == "cô - trò" || l == "cô trò" || l == "trò-cô" || l == "trò - cô" || l == "trò cô" ||
                    l.startsWith("teacher(f)") || l.startsWith("teacher (f)") ->
                    Pair(
                        "\n  • Vai [cô]: tự xưng \"cô\", gọi đối phương \"em\"" +
                        "\n  • Vai [trò]: tự xưng \"em\", gọi đối phương \"cô\"",
                        buildAnatomyNotes("cô", Gender.FEMALE, "trò", Gender.UNKNOWN)
                    )
                l == "vợ-chồng" || l == "vợ - chồng" || l == "vợ chồng" || l == "vo chong" ||
                    l == "wife-husband" || l == "wife - husband" ->
                    Pair(
                        "\n  • Vai [vợ]: tự xưng \"em\", gọi đối phương \"anh\"" +
                        "\n  • Vai [chồng]: tự xưng \"anh\", gọi đối phương \"em\"",
                        buildAnatomyNotes("vợ", Gender.FEMALE, "chồng", Gender.MALE)
                    )
                l == "chồng-vợ" || l == "chồng - vợ" || l == "chồng vợ" || l == "chong vo" ||
                    l == "husband-wife" || l == "husband - wife" ->
                    Pair(
                        "\n  • Vai [chồng]: tự xưng \"anh\", gọi đối phương \"em\"" +
                        "\n  • Vai [vợ]: tự xưng \"em\", gọi đối phương \"anh\"",
                        buildAnatomyNotes("chồng", Gender.MALE, "vợ", Gender.FEMALE)
                    )
                l == "mẹ-con" || l == "mẹ - con" || l == "mẹ con" || l == "con-mẹ" || l == "con - mẹ" || l == "con mẹ" ||
                    l == "mother-child" || l == "mother - child" ->
                    Pair(
                        "\n  • Vai [mẹ]: tự xưng \"mẹ\", gọi đối phương \"con\"" +
                        "\n  • Vai [con]: tự xưng \"con\", gọi đối phương \"mẹ\"",
                        buildAnatomyNotes("mẹ", Gender.FEMALE, "con", Gender.UNKNOWN)
                    )
                l == "bố-con" || l == "bố - con" || l == "bố con" || l == "con-bố" || l == "con - bố" || l == "con bố" ||
                    l == "father-child" || l == "father - child" ->
                    Pair(
                        "\n  • Vai [bố]: tự xưng \"bố\", gọi đối phương \"con\"" +
                        "\n  • Vai [con]: tự xưng \"con\", gọi đối phương \"bố\"",
                        buildAnatomyNotes("bố", Gender.MALE, "con", Gender.UNKNOWN)
                    )
                l == "bà-cháu" || l == "bà - cháu" || l == "bà cháu" || l == "cháu-bà" || l == "cháu - bà" || l == "cháu bà" ||
                    l == "grandma-grandchild" || l == "grandma - grandchild" ->
                    Pair(
                        "\n  • Vai [bà]: tự xưng \"bà\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"bà\"",
                        buildAnatomyNotes("bà", Gender.FEMALE, "cháu", Gender.UNKNOWN)
                    )
                l == "ông-cháu" || l == "ông - cháu" || l == "ông cháu" || l == "cháu-ông" || l == "cháu - ông" || l == "cháu ông" ||
                    l == "grandpa-grandchild" || l == "grandpa - grandchild" ->
                    Pair(
                        "\n  • Vai [ông]: tự xưng \"ông\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"ông\"",
                        buildAnatomyNotes("ông", Gender.MALE, "cháu", Gender.UNKNOWN)
                    )
                l == "dì-cháu" || l == "dì - cháu" || l == "dì cháu" || l == "cháu-dì" || l == "cháu - dì" || l == "cháu dì" ||
                    l == "aunt-niece" || l == "aunt - niece" ->
                    Pair(
                        "\n  • Vai [dì]: tự xưng \"dì\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"dì\"",
                        buildAnatomyNotes("dì", Gender.FEMALE, "cháu", Gender.UNKNOWN)
                    )
                l == "cô-cháu" || l == "cô - cháu" || l == "cô cháu" || l == "cháu-cô" || l == "cháu - cô" || l == "cháu cô" ||
                    l == "aunt-nephew" || l == "aunt - nephew" ->
                    Pair(
                        "\n  • Vai [cô]: tự xưng \"cô\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"cô\"",
                        buildAnatomyNotes("cô", Gender.FEMALE, "cháu", Gender.UNKNOWN)
                    )
                l == "chú-cháu" || l == "chú - cháu" || l == "chú cháu" || l == "cháu-chú" || l == "cháu - chú" || l == "cháu chú" ||
                    l == "uncle-nephew" || l == "uncle - nephew" ->
                    Pair(
                        "\n  • Vai [chú]: tự xưng \"chú\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"chú\"",
                        buildAnatomyNotes("chú", Gender.MALE, "cháu", Gender.UNKNOWN)
                    )
                l == "bác-cháu" || l == "bác - cháu" || l == "bác cháu" || l == "cháu-bác" || l == "cháu - bác" || l == "cháu bác" ||
                    l == "uncle/aunt-nephew/niece" || l == "uncle/aunt - nephew/niece" ->
                    Pair(
                        "\n  • Vai [bác]: tự xưng \"bác\", gọi đối phương \"cháu\"" +
                        "\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"bác\"",
                        buildAnatomyNotes("bác", Gender.MALE, "cháu", Gender.UNKNOWN)
                    )
                l == "anh-em" || l == "anh - em" || l == "anh em" || l == "em-anh" || l == "em - anh" || l == "em anh" ||
                    l.startsWith("siblings (older bro)") ->
                    Pair(
                        "\n  • Vai [anh]: tự xưng \"anh\", gọi đối phương \"em\"" +
                        "\n  • Vai [em]: tự xưng \"em\", gọi đối phương \"anh\"",
                        buildAnatomyNotes("anh", Gender.MALE, "em", Gender.UNKNOWN)
                    )
                l == "chị-em" || l == "chị - em" || l == "chị em" || l == "em-chị" || l == "em - chị" || l == "em chị" ||
                    l.startsWith("siblings (older sis)") ->
                    Pair(
                        "\n  • Vai [chị]: tự xưng \"chị\", gọi đối phương \"em\"" +
                        "\n  • Vai [em]: tự xưng \"em\", gọi đối phương \"chị\"",
                        buildAnatomyNotes("chị", Gender.FEMALE, "em", Gender.UNKNOWN)
                    )
                else -> null
            }

            if (presetInstruction != null) {
                val (roleLines, anatomyNotes) = presetInstruction
                "⚠️ QUAN HỆ NHÂN VẬT: $cleanRel" +
                "\nXưng hô BẮT BUỘC — TUYỆT ĐỐI KHÔNG dùng \"anh/em\" mặc định:" +
                roleLines +
                anatomyNotes +
                innerNote
            } else if (rel.contains("-")) {
                val parts = rel.split("-").map { it.trim() }.filter { it.isNotBlank() }
                val looksLikeRolePair = parts.size == 2 &&
                    !parts[0].contains(",") && !parts[1].contains(",") &&
                    parts[0].split(Regex("""\s+""")).size <= 3 &&
                    parts[1].split(Regex("""\s+""")).size <= 3
                if (looksLikeRolePair) {
                    val a = parts[0]; val b = parts[1]
                    val genderA = detectGender(a)
                    val genderB = detectGender(b)
                    val nameA = stripGenderHint(a)
                    val nameB = stripGenderHint(b)
                    val anatomyNotes = buildAnatomyNotes(nameA, genderA, nameB, genderB)
                    val roleLines = when {
                        (nameA == "thầy" && nameB == "trò") || (nameA == "cô" && nameB == "trò") ->
                            "\n  • Vai [$nameA]: tự xưng \"$nameA\", gọi đối phương \"em\"" +
                            "\n  • Vai [$nameB]: tự xưng \"em\", gọi đối phương \"$nameA\""
                        (nameA == "trò" && nameB == "thầy") || (nameA == "trò" && nameB == "cô") ->
                            "\n  • Vai [$nameB]: tự xưng \"$nameB\", gọi đối phương \"em\"" +
                            "\n  • Vai [$nameA]: tự xưng \"em\", gọi đối phương \"$nameB\""
                        (nameA == "chủ" && nameB == "tớ") || (nameA == "chủ nhân" && nameB == "người hầu") ->
                            "\n  • Vai [$nameA]: tự xưng \"ta\", gọi đối phương \"ngươi\"" +
                            "\n  • Vai [$nameB]: tự xưng \"tôi\", gọi đối phương \"ngài\""
                        (nameA == "tớ" && nameB == "chủ") || (nameA == "người hầu" && nameB == "chủ nhân") ->
                            "\n  • Vai [$nameB]: tự xưng \"ta\", gọi đối phương \"ngươi\"" +
                            "\n  • Vai [$nameA]: tự xưng \"tôi\", gọi đối phương \"ngài\""
                        (nameA == "vợ" && nameB == "chồng") ->
                            "\n  • Vai [$nameA]: tự xưng \"em\", gọi đối phương \"anh\"" +
                            "\n  • Vai [$nameB]: tự xưng \"anh\", gọi đối phương \"em\""
                        (nameA == "chồng" && nameB == "vợ") ->
                            "\n  • Vai [$nameA]: tự xưng \"anh\", gọi đối phương \"em\"" +
                            "\n  • Vai [$nameB]: tự xưng \"em\", gọi đối phương \"anh\""
                        else ->
                            "\n  • Vai [$nameA]: tự xưng \"$nameA\", gọi đối phương \"$nameB\"" +
                            "\n  • Vai [$nameB]: tự xưng \"$nameB\", gọi đối phương \"$nameA\""
                    }
                    "⚠️ QUAN HỆ NHÂN VẬT: $rel" +
                    "\nXưng hô BẮT BUỘC — TUYỆT ĐỐI KHÔNG dùng \"anh/em\" mặc định:" +
                    roleLines +
                    anatomyNotes +
                    innerNote
                } else {
                    "⚠️ QUAN HỆ NHÂN VẬT: $rel" +
                    "\nXưng hô theo quan hệ \"$rel\" — KHÔNG dùng \"anh/em\" mặc định. Dùng cậu/mày/tao nếu thân mật." +
                    innerNote
                }
            } else {
                "⚠️ QUAN HỆ NHÂN VẬT: $cleanRel" +
                "\nXưng hô BẮT BUỘC — TUYỆT ĐỐI KHÔNG dùng \"anh/em\" mặc định:" +
                "\nXưng hô theo quan hệ \"$cleanRel\" — KHÔNG dùng \"anh/em\" mặc định. Dùng cậu/mày/tao nếu thân mật." +
                innerNote
            }
        } else {
            // Skip extractAnatomyNotes nếu rel đã chứa mô tả anatomy đầy đủ
            // (từ Quick Panel generateInstruction()), tránh nhân đôi thông tin giới tính
            val alreadyHasAnatomy = rel.contains("có dương vật") || rel.contains("có cặc") ||
                rel.contains("has penis") || rel.contains("có lồn") || rel.contains("has vagina")
            val anatomyNotes = if (alreadyHasAnatomy) "" else extractAnatomyNotes(rel)
            val suggestedInner = customInner.ifEmpty { getDefaultInnerThoughtPronouns(rel) ?: "" }
            val innerDefaultText = if (suggestedInner.isNotBlank()) {
                if (customInner.isNotEmpty()) " (xưng hô nội tâm: \"$suggestedInner\")"
                else " (mặc định: \"$suggestedInner\")"
            } else ""
            val sheetRules = if (bubbleDistinction) {
                "\n  • [THOẠI]: dùng đúng xưng hô theo character sheet." +
                "\n  • [NỘI TÂM] & [NGOÀI] (Tự sự/Suy nghĩ): KHÔNG dùng xưng hô trực tiếp. Bắt buộc tuân thủ nhãn [NỘI TÂM | XƯNG HÔ: ...] nếu có$innerDefaultText. Nếu không, bản thân xưng \"tôi/mình\", nhắc đến người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", nhắc đến người ít tuổi dùng \"thằng bé/con bé/nó...\"."
            } else {
                "\n  • Lời thoại trực tiếp: dùng đúng xưng hô theo character sheet." +
                "\n  • Suy nghĩ nội tâm / tự sự (tự suy luận theo ngữ cảnh): KHÔNG dùng xưng hô trực tiếp$innerDefaultText. Bản thân xưng \"tôi/mình\", nhắc đến người lớn tuổi dùng \"ông ấy/bà ấy/dì ấy...\", nhắc đến người ít tuổi dùng \"thằng bé/con bé/nó...\"."
            }
            "⚠️ CHARACTER SHEET — xưng hô theo đúng mô tả từng nhân vật bên dưới:" +
            "\n$rel" +
            anatomyNotes +
            "\n---" +
            "\nQuy tắc tổng quát:" +
            "\n  • Mỗi nhân vật xưng hô khác nhau tuỳ đối tượng — áp dụng đúng theo mô tả." +
            sheetRules
        }
    }

    // Detect gender from role string: "(trai)"/"(nam)"/"(m)" → MALE, "(gái)"/"(nữ)"/"(f)" → FEMALE
    // Also infer from role name when no hint: "dì/cô/mẹ/chị/bà" → FEMALE, "chú/bác/anh/ông/em trai" → MALE
    private enum class Gender { MALE, FEMALE, UNKNOWN }

    private fun detectGender(role: String): Gender {
        val lower = role.lowercase()
        // Explicit hints take priority
        if (Regex("""\((trai|nam|boy|male|m|đàn ông)\)""").containsMatchIn(lower)) return Gender.MALE
        if (Regex("""\((gái|nữ|girl|female|f|đàn bà|phụ nữ)\)""").containsMatchIn(lower)) return Gender.FEMALE
        
        // Infer from Vietnamese/English role names
        val femaleRoles = listOf(
            "dì", "cô", "mẹ", "má", "u", "chị", "bà", "vợ", "mợ", "thím", "bác gái", 
            "con gái", "em gái", "chị gái", "cháu gái", "bạn gái", "nữ", "gái", "cô bé", "chị dâu", "em dâu",
            "mẹ vợ", "mẹ chồng", "bà nội", "bà ngoại", "mẹ nuôi",
            "phu nhân", "tiểu thư", "công chúa", "thánh nữ", "nữ sinh", "nữ vương", "nữ thần", "cô giáo",
            "mother", "mom", "mommy", "sister", "aunt", "auntie", "grandma", "grandmother", "daughter", "wife", "girl",
            "girlfriend", "niece", "milf", "stepmom", "stepsister", "lady", "princess", "queen", "goddess", "female"
        )
        val maleRoles   = listOf(
            "chú", "bác", "cậu", "dượng", "ba", "bố", "tía", "cha", "anh", "ông", "chồng", "bác trai", 
            "con trai", "em trai", "anh trai", "cháu trai", "bạn trai", "nam", "trai", "cậu bé", "anh rể", "em rể",
            "bố vợ", "bố chồng", "ông nội", "ông ngoại", "bố nuôi",
            "thiếu gia", "hoàng tử", "nam sinh", "vua", "nam thần", "thầy giáo",
            "father", "dad", "daddy", "brother", "uncle", "grandpa", "grandfather", "son", "husband", "boy",
            "boyfriend", "nephew", "stepdad", "stepbrother", "sir", "prince", "king", "god", "male"
        )
        // Check after stripping hint
        val name = stripGenderHint(role).lowercase().trim()
        if (femaleRoles.any { name == it || name.startsWith("$it ") }) return Gender.FEMALE
        if (maleRoles.any  { name == it || name.startsWith("$it ") }) return Gender.MALE
        return Gender.UNKNOWN
    }

    private fun stripGenderHint(role: String): String =
        role.replace(Regex("""\s*\((trai|gái|nam|nữ|boy|girl|male|female|m|f|đàn ông|đàn bà|phụ nữ)\)""", RegexOption.IGNORE_CASE), "").trim()

    private fun buildAnatomyNotes(nameA: String, gA: Gender, nameB: String, gB: Gender): String {
        // Skip entirely if neither character has a known gender — no useful info to give
        if (gA == Gender.UNKNOWN && gB == Gender.UNKNOWN) return ""
        fun anatomyFor(name: String, g: Gender) = when (g) {
            Gender.MALE    -> "[$name] là NAM: có cặc/tinh hoàn; KHÔNG có lồn/vú/tử cung; KHÔNG thể mang thai/sinh con."
            Gender.FEMALE  -> "[$name] là NỮ: có lồn/vú/tử cung; có thể mang thai/sinh con; KHÔNG có cặc/tinh hoàn."
            Gender.UNKNOWN -> "[$name] — giới tính chưa rõ: KHÔNG tự gán, KHÔNG thêm/bớt bộ phận sinh dục."
        }
        val lines = listOf(anatomyFor(nameA, gA), anatomyFor(nameB, gB))
        return "\n⚠️ GIỚI TÍNH & GIẢI PHẪU — bắt buộc khi dịch cảnh 18+:\n" +
            lines.joinToString("\n") { "  • $it" } +
            "\n  • Quy chiếu chủ sở hữu khi câu lược chủ ngữ: bộ phận/sinh lý nam luôn thuộc vai NAM, nữ luôn thuộc vai NỮ; mặc định vai NAM chủ động (đưa vào/thúc/bắn) trừ khi ngữ cảnh nói ngược lại."
    }

    /**
     * Parse anatomy notes từ instruction text đã được generateInstruction() tạo ra.
     * Tìm các dòng "• X — NAM/NỮ/giới tính chưa rõ" và tái tạo ⚠️ GIẢI PHẪU block.
     * Trả "" nếu không có nhân vật nào có giới tính xác định.
     */
    private fun extractAnatomyNotes(rel: String): String {
        val entries = mutableListOf<String>()
        for (line in rel.lines()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("•")) continue
            val charPart = trimmed.removePrefix("•").trim()
            val dashIdx = charPart.indexOf(" — ")
            if (dashIdx < 0) continue
            val nameStr = charPart.substring(0, dashIdx).trim()
            val genderStr = charPart.substring(dashIdx + 3)
            val note = when {
                genderStr.startsWith("NAM") || genderStr.startsWith("MALE") ->
                    "[$nameStr] là NAM: có cặc/tinh hoàn; KHÔNG có lồn/vú/tử cung; KHÔNG thể mang thai/sinh con."
                genderStr.startsWith("NỮ") || genderStr.startsWith("FEMALE") ->
                    "[$nameStr] là NỮ: có lồn/vú/tử cung; có thể mang thai/sinh con; KHÔNG có cặc/tinh hoàn."
                genderStr.startsWith("giới tính chưa rõ") || genderStr.startsWith("gender unclear") ->
                    "[$nameStr] — giới tính chưa rõ: KHÔNG tự gán, KHÔNG thêm/bớt bộ phận sinh dục."
                else -> null
            } ?: continue
            entries += note
        }
        // Only emit block if at least one character has known gender; unknowns alone add no useful info
        val hasKnown = entries.any { it.contains("là NAM") || it.contains("là NỮ") }
        if (!hasKnown) return ""
        return "\n⚠️ GIỚI TÍNH & GIẢI PHẪU — bắt buộc khi dịch cảnh 18+:\n" +
            entries.joinToString("\n") { "  • $it" } +
            "\n  • Quy chiếu chủ sở hữu khi câu lược chủ ngữ: bộ phận/sinh lý nam luôn thuộc vai NAM, nữ luôn thuộc vai NỮ; mặc định vai NAM chủ động (đưa vào/thúc/bắn) trừ khi ngữ cảnh nói ngược lại."
    }

    fun getDefaultInnerThoughtPronouns(presetOrRel: String): String? {
        val l = presetOrRel.trim().lowercase()
        if (l.isEmpty()) return null
        if (l.contains("ấy") || l.contains("thằng bé") || l.contains("con bé") || l.contains("cậu ta") ||
            (l.contains("/") && (l.contains("hắn") || l.contains(" ả") || l.contains("-ả") || l.contains("ngài") || l.contains("ngươi")))) {
            return null
        }
        return when {
            // Cô-trò / Teacher(f)
            l.contains("cô-trò") || l.contains("cô - trò") || l.contains("cô trò") || l.contains("trò-cô") || l.contains("trò cô") ||
                l.contains("teacher(f)") || l.contains("teacher (f)") ->
                "tôi - bà ấy / tôi - thằng bé"

            // Bác-cháu / Uncle/aunt (Must be checked before generic aunt)
            l.contains("bác") || l.contains("uncle/aunt") || l.contains("uncle / aunt") ->
                "tôi - ông ấy / tôi - thằng bé"

            // Mẹ-con / Dì-cháu / Cô-cháu / Bà-cháu
            l.contains("mẹ") || l.contains("dì") || l.contains("bà") ||
                l.contains("cô-cháu") || l.contains("cô - cháu") || l.contains("cô cháu") || l.contains("cháu-cô") || l.contains("cháu cô") ||
                (l.contains("cô") && (l.contains("cháu") || l.contains("trò"))) ||
                l.contains("mother") || l.contains("mom") || l.contains("aunt") || l.contains("grandma") || l.contains("grandmother") ->
                "tôi - bà ấy / tôi - thằng bé"

            // Bố-con / Chú-cháu / Ông-cháu / Thầy-trò
            l.contains("bố") || l.contains("ba") || l.contains("cha") ||
                l.contains("chú") || l.contains("ông") || l.contains("thầy") ||
                l.contains("father") || l.contains("dad") || l.contains("uncle") ||
                l.contains("grandpa") || l.contains("grandfather") || l.contains("teacher") ->
                "tôi - ông ấy / tôi - thằng bé"

            // Bạn bè
            l.contains("bạn") || l.contains("ban be") || l.contains("friend") ->
                "mình - cậu ấy / mình - cô ấy"

            // Vợ-chồng / Người yêu
            l.contains("vợ") || l.contains("chồng") || l.contains("vo chong") || l.contains("chong vo") ||
                l.contains("người yêu") || l.contains("nguoi yeu") ||
                l.contains("wife") || l.contains("husband") || l.contains("lover") ->
                "mình - cô ấy / mình - anh ấy"

            // Kẻ thù
            l.contains("thù") || l.contains("ke thu") || l.contains("enem") ->
                "mình - hắn / tôi - ả"

            // Người lạ
            l.contains("người lạ") || l.contains("nguoi la") || l.contains("stranger") || l == "lạ" ->
                "tôi - cô ấy / tôi - anh ấy"

            // Chủ-tớ
            l.contains("chủ") || l.contains("tớ") || l.contains("chu to") || l.contains("to chu") ||
                l.contains("chủ nhân") || l.contains("người hầu") ||
                l.contains("master") || l.contains("servant") ->
                "ta - ngươi / tôi - ngài"

            // Anh-em / Chị-em
            l.contains("anh-em") || l.contains("anh - em") || l.contains("anh em") || l.contains("em-anh") || l.contains("em anh") ||
                l.contains("chị-em") || l.contains("chị - em") || l.contains("chị em") || l.contains("em-chị") || l.contains("em chị") ||
                l.contains("brother") || l.contains("sister") || l.contains("sibling") ->
                "mình - cô ấy / mình - anh ấy"

            else -> null
        }
    }

    fun getDefaultDialoguePronouns(presetOrRel: String): String? {
        val l = presetOrRel.trim().lowercase()
        if (l.isEmpty()) return null
        return when {
            // Bạn bè
            l == "bạn bè" || l == "bạn" || l == "friends" || l == "friend" || l == "ban be" -> "cậu - tớ"

            // Kẻ thù
            l == "kẻ thù" || l == "thù" || l == "enemies" || l == "enemy" || l == "ke thu" -> "mày - tao"

            // Người lạ
            l == "người lạ" || l == "stranger" || l == "strangers" || l == "nguoi la" || l == "lạ" -> "tôi - bạn"

            // Chủ-tớ
            l == "chủ-tớ" || l == "chủ - tớ" || l == "chủ tớ" || l == "tớ-chủ" || l == "tớ - chủ" || l == "tớ chủ" ||
                l == "chủ nhân-người hầu" || l == "chủ nhân - người hầu" || l == "chủ nhân người hầu" ||
                l == "master-servant" || l == "master - servant" -> "ta - ngươi / tôi - ngài"

            // Thầy-trò
            l == "thầy-trò" || l == "thầy - trò" || l == "thầy trò" || l == "trò-thầy" || l == "trò - thầy" || l == "trò thầy" ||
                l.startsWith("teacher(m)") || l.startsWith("teacher (m)") -> "thầy - em"

            // Cô-trò
            l == "cô-trò" || l == "cô - trò" || l == "cô trò" || l == "trò-cô" || l == "trò - cô" || l == "trò cô" ||
                l.startsWith("teacher(f)") || l.startsWith("teacher (f)") -> "cô - em"

            // Vợ-chồng
            l == "vợ-chồng" || l == "vợ - chồng" || l == "vợ chồng" ||
                l == "chồng-vợ" || l == "chồng - vợ" || l == "chồng vợ" ||
                l == "vo chong" || l == "chong vo" ||
                l == "wife-husband" || l == "husband-wife" || l == "wife - husband" || l == "husband - wife" -> "anh - em"

            // Người yêu
            l.contains("người yêu") || l.contains("nguoi yeu") || l.contains("lover") -> "anh - em"

            // Mẹ-con
            l == "mẹ-con" || l == "mẹ - con" || l == "mẹ con" || l == "con-mẹ" || l == "con - mẹ" || l == "con mẹ" ||
                l == "mother-child" || l == "mother - child" -> "mẹ - con"

            // Bố-con
            l == "bố-con" || l == "bố - con" || l == "bố con" || l == "con-bố" || l == "con - bố" || l == "con bố" ||
                l == "father-child" || l == "father - child" -> "bố - con"

            // Bà-cháu
            l == "bà-cháu" || l == "bà - cháu" || l == "bà cháu" || l == "cháu-bà" || l == "cháu - bà" || l == "cháu bà" ||
                l == "grandma-grandchild" || l == "grandma - grandchild" -> "bà - cháu"

            // Ông-cháu
            l == "ông-cháu" || l == "ông - cháu" || l == "ông cháu" || l == "cháu-ông" || l == "cháu - ông" || l == "cháu ông" ||
                l == "grandpa-grandchild" || l == "grandpa - grandchild" -> "ông - cháu"

            // Dì-cháu
            l == "dì-cháu" || l == "dì - cháu" || l == "dì cháu" || l == "cháu-dì" || l == "cháu - dì" || l == "cháu dì" ||
                l == "aunt-niece" || l == "aunt - niece" -> "dì - cháu"

            // Cô-cháu
            l == "cô-cháu" || l == "cô - cháu" || l == "cô cháu" || l == "cháu-cô" || l == "cháu - cô" || l == "cháu cô" ||
                l == "aunt-nephew" || l == "aunt - nephew" -> "cô - cháu"

            // Chú-cháu
            l == "chú-cháu" || l == "chú - cháu" || l == "chú cháu" || l == "cháu-chú" || l == "cháu - chú" || l == "cháu chú" ||
                l == "uncle-nephew" || l == "uncle - nephew" -> "chú - cháu"

            // Bác-cháu
            l == "bác-cháu" || l == "bác - cháu" || l == "bác cháu" || l == "cháu-bác" || l == "cháu - bác" || l == "cháu bác" ||
                l == "uncle/aunt-nephew/niece" || l == "uncle/aunt - nephew/niece" -> "bác - cháu"

            // Anh-em
            l == "anh-em" || l == "anh - em" || l == "anh em" || l == "em-anh" || l == "em - anh" || l == "em anh" ||
                l.startsWith("siblings (older bro)") -> "anh - em"

            // Chị-em
            l == "chị-em" || l == "chị - em" || l == "chị em" || l == "em-chị" || l == "em - chị" || l == "em chị" ||
                l.startsWith("siblings (older sis)") -> "chị - em"

            else -> null
        }
    }

    const val DEFAULT_INNER_THOUGHT_PRONOUNS = "tôi-bà ấy/tôi-thằng bé/mình-hắn"

    /**
     * Regex khớp các nhãn bóng thoại dạng ngoặc:
     *   [THOẠI], [NỘI TÂM], [NGOÀI]
     *   [THOẠI | XƯNG HÔ: ...]
     *   [NỘI TÂM | XƯNG HÔ: ...]
     * Hỗ trợ:
     *   - Dấu ngoặc ASCII `[...]`, unicode `【...】`, `［...］`, `(...)`
     *   - Markdown wrap: `**[...]**`, `*[...]*`
     *   - Ký tự phân cách thừa phía sau: `:`, `-`, `–`, `—`
     */
    val BUBBLE_TAG_REGEX = Regex(
        """(?:\*{1,3})?[\[【［(（《〈]\s*(?:(?:THOẠI|THOAI|NỘI\s*TÂM|NOI\s*TAM|NGOÀI|NGOAI|THOUGHT|DIALOGUE|SPEECH|MONOLOGUE|NARRATION|SUY\s*NGHĨ|SUY\s*NGHI|ĐỘC\s*THOẠI|DOC\s*THOAI)(?:\s*[|:\-–—/][^\]】］)）》〉\n]*)?)\s*[\]】］)）》〉](?:\*{1,3})?\s*[:\-–—]?\s*""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Regex khớp các nhãn bóng thoại không có ngoặc (do LLM leak hoặc format sai):
     *   THOẠI | XƯNG HÔ: ...:
     *   THOẠI | XƯNG HÔ: ... -
     *   THOẠI: XƯNG HÔ: ...:
     *   THOẠI - XƯNG HÔ: ...:
     *   NỘI TÂM | XƯNG HÔ: ...:
     *   NỘI TÂM | XƯNG HÔ: ... -
     *   XƯNG HÔ: ...:
     *   THOẠI: / THOẠI - / THOẠI. / THOẠI
     *   NỘI TÂM: / NỘI TÂM - / NỘI TÂM. / NỘI TÂM
     *   NGOÀI: / NGOÀI -
     */
    val BUBBLE_TAG_UNBRACKETED_REGEX = Regex(
        """^\s*(?:\*{1,3})?(?:(?:(?:THOẠI|THOAI|NỘI\s*TÂM|NOI\s*TAM)\s*\|\s*(?:XƯNG\s*HÔ\s*[:\-–—]?\s*)?|(?:THOẠI|THOAI|NỘI\s*TÂM|NOI\s*TAM)\s*[:\-–—/]\s*XƯNG\s*HÔ\s*[:\-–—]?\s*|XƯNG\s*HÔ\s*[:\-–—]\s*)[^:\n\-–—/\s]{1,15}(?:\s+[^:\n\-–—/\s]{1,15})?(?:\s*[-–—/]\s*[^:\n\-–—/\s]{1,15}(?:\s+[^:\n\-–—/\s]{1,15})?){0,3}(?:\*{1,3})?(?:\s*[:\-–—.]\s*|\s+[-–—]\s+)|(?:THOẠI|THOAI|NỘI\s*TÂM|NOI\s*TAM)(?:\*{1,3})?(?:\s*[:\-–—.]\s*|\s+)|(?:NGOÀI|NGOAI)(?:\*{1,3})?\s*[:\-–—.]\s*)""",
        RegexOption.IGNORE_CASE
    )

    private fun cleanPronounsTag(input: String, tagType: String): String {
        var raw = input.trim()
        if (raw.isEmpty()) return ""

        val openChars = charArrayOf('[', '【', '［', '(', '（', '《', '〈')
        val closeChars = charArrayOf(']', '】', '］', ')', '）', '》', '〉')

        var changed = true
        var loops = 0
        while (changed && loops < 10) {
            loops++
            changed = false
            val prev = raw
            raw = raw.trim()

            // Strip outer markdown: **...**, *...*, `...`, ~...~, "...", '...'
            if ((raw.startsWith("**") && raw.endsWith("**") && raw.length >= 4) ||
                (raw.startsWith("__") && raw.endsWith("__") && raw.length >= 4)) {
                raw = raw.substring(2, raw.length - 2).trim()
                changed = true
            }
            if ((raw.startsWith("*") && raw.endsWith("*") && raw.length >= 2) ||
                (raw.startsWith("_") && raw.endsWith("_") && raw.length >= 2) ||
                (raw.startsWith("`") && raw.endsWith("`") && raw.length >= 2) ||
                (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) ||
                (raw.startsWith("“") && raw.endsWith("”") && raw.length >= 2) ||
                (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2)) {
                raw = raw.substring(1, raw.length - 1).trim()
                changed = true
            }

            // Strip trailing delimiters / punctuation
            val strippedSuffix = raw.trimEnd(':', '-', '–', '—', '.', ';', ' ', '\t')
            if (strippedSuffix != raw) {
                raw = strippedSuffix
                changed = true
            }

            // Strip brackets
            for (i in openChars.indices) {
                val o = openChars[i]
                val c = closeChars[i]
                if (raw.startsWith(o) && raw.endsWith(c) && raw.length >= 2) {
                    raw = raw.substring(1, raw.length - 1).trim()
                    changed = true
                    break
                }
            }

            // Strip prefix: THOẠI or NỘI TÂM
            if (raw.startsWith("THOẠI", ignoreCase = true)) {
                raw = raw.substring(5).trimStart(' ', '\t', '|', ':', '-', '–', '—', '/')
                changed = true
            } else if (raw.startsWith("NỘI TÂM", ignoreCase = true) || raw.startsWith("NOI TAM", ignoreCase = true)) {
                raw = raw.substring(7).trimStart(' ', '\t', '|', ':', '-', '–', '—', '/')
                changed = true
            }

            // Strip prefix: XƯNG HÔ
            if (raw.startsWith("XƯNG HÔ", ignoreCase = true) || raw.startsWith("XUNG HO", ignoreCase = true)) {
                raw = raw.substring(7).trimStart(' ', '\t', ':', '-', '–', '—', '|', '/')
                changed = true
            }

            if (raw != prev) {
                changed = true
            }
        }

        return raw.trim()
    }

    fun buildDialogueTag(relationship: String? = null): String {
        var raw = relationship?.trim() ?: ""
        if (raw.isEmpty()) {
            return "[THOẠI]"
        }

        // Direct preset match check
        val rawPresetDialogue = getDefaultDialoguePronouns(raw)
        if (rawPresetDialogue != null) {
            return "[THOẠI | XƯNG HÔ: $rawPresetDialogue]"
        }

        // Parse structured JSON if present
        if (raw.startsWith("{") && raw.endsWith("}")) {
            try {
                val json = org.json.JSONObject(raw)
                val rels = json.optJSONArray("relations")
                if (rels != null && rels.length() > 0) {
                    val pairs = mutableListOf<String>()
                    for (i in 0 until rels.length()) {
                        val r = rels.getJSONObject(i)
                        val s = r.optString("selfPronoun", "").trim()
                        val c = r.optString("callPronoun", "").trim()
                        if (s.isNotEmpty() && c.isNotEmpty()) {
                            pairs.add("$s - $c")
                        } else if (s.isNotEmpty()) {
                            pairs.add(s)
                        } else if (c.isNotEmpty()) {
                            pairs.add(c)
                        }
                    }
                    if (pairs.isNotEmpty()) {
                        raw = pairs.joinToString(" / ")
                    }
                }
            } catch (_: Exception) {}
        }

        // If multi-line text (e.g. character sheet or QuickPanel generated instruction),
        // try extracting pronouns from "xưng ..." / "self-address ..." and "gọi ... là ..." / "calls ..." lines
        if (raw.contains("\n") || raw.contains("\r")) {
            val extractedPairs = mutableListOf<String>()
            val selfRegex = Regex("""(?:tự\s+xưng|xưng|self-address)\s*[:=]?\s*["“]([^"”]+)["”]""", RegexOption.IGNORE_CASE)
            val callRegex = Regex("""(?:gọi\s+.*?|calls\s+.*?)\s*["“]([^"”]+)["”]""", RegexOption.IGNORE_CASE)
            for (line in raw.lines()) {
                val selfMatch = selfRegex.find(line)?.groupValues?.get(1)?.trim()
                val callMatch = callRegex.find(line)?.groupValues?.get(1)?.trim()
                if (!selfMatch.isNullOrEmpty() && !callMatch.isNullOrEmpty()) {
                    extractedPairs.add("$selfMatch - $callMatch")
                } else if (!selfMatch.isNullOrEmpty()) {
                    extractedPairs.add(selfMatch)
                } else if (!callMatch.isNullOrEmpty()) {
                    extractedPairs.add(callMatch)
                }
            }
            if (extractedPairs.isNotEmpty()) {
                val seen = mutableSetOf<Set<String>>()
                val uniquePairs = mutableListOf<String>()
                for (p in extractedPairs) {
                    val tokens = p.split("-").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    val tokenSet = tokens.toSet()
                    if (tokens.size == 2 && tokenSet.size == 2) {
                        if (!seen.add(tokenSet)) continue
                    } else {
                        if (!seen.add(setOf(p.lowercase()))) continue
                    }
                    uniquePairs.add(p)
                }
                raw = uniquePairs.joinToString(" / ")
            } else {
                // Check if there is an explicit QUAN HỆ line
                val relMatch = Regex("""(?:QUAN\s*HỆ\s*NHÂN\s*VẬT|QUAN\s*HỆ|CHARACTER\s*RELATIONSHIP)\s*[:\-]\s*([^\n]+)""", RegexOption.IGNORE_CASE).find(raw)
                val relLine = relMatch?.groupValues?.get(1)?.trim()
                if (!relLine.isNullOrEmpty()) {
                    raw = relLine
                } else {
                    return "[THOẠI]"
                }
            }
        }

        val cleaned = cleanPronounsTag(raw, "THOẠI")
        if (cleaned.isEmpty()) {
            return "[THOẠI]"
        }
        val defaultDialogue = getDefaultDialoguePronouns(cleaned)
        if (defaultDialogue != null) {
            return "[THOẠI | XƯNG HÔ: $defaultDialogue]"
        }
        return "[THOẠI | XƯNG HÔ: $cleaned]"
    }

    fun buildInnerThoughtTag(
        customPronouns: String? = null,
        fallbackRelationship: String? = null,
        defaultToBareTag: Boolean = false
    ): String {
        var raw = customPronouns?.trim() ?: ""
        if (raw.isEmpty()) {
            if (!fallbackRelationship.isNullOrBlank()) {
                val fromRel = getDefaultInnerThoughtPronouns(fallbackRelationship)
                if (fromRel != null) {
                    return "[NỘI TÂM | XƯNG HÔ: $fromRel]"
                }
            }
            return if (defaultToBareTag) "[NỘI TÂM]" else "[NỘI TÂM | XƯNG HÔ: $DEFAULT_INNER_THOUGHT_PRONOUNS]"
        }
        val presetInner = getDefaultInnerThoughtPronouns(raw)
        if (presetInner != null) {
            return "[NỘI TÂM | XƯNG HÔ: $presetInner]"
        }
        val cleaned = cleanPronounsTag(raw, "NỘI TÂM")
        if (cleaned.isEmpty()) {
            if (!fallbackRelationship.isNullOrBlank()) {
                val fromRel = getDefaultInnerThoughtPronouns(fallbackRelationship)
                if (fromRel != null) {
                    return "[NỘI TÂM | XƯNG HÔ: $fromRel]"
                }
            }
            return if (defaultToBareTag) "[NỘI TÂM]" else "[NỘI TÂM | XƯNG HÔ: $DEFAULT_INNER_THOUGHT_PRONOUNS]"
        }
        val cleanedPresetInner = getDefaultInnerThoughtPronouns(cleaned)
        if (cleanedPresetInner != null) {
            return "[NỘI TÂM | XƯNG HÔ: $cleanedPresetInner]"
        }
        return "[NỘI TÂM | XƯNG HÔ: $cleaned]"
    }

    private val DIALOGUE_INDICATORS_REGEX = Regex(
        """(?:^|[、,!?！？\s])(?:ねえ|おい[、,！!\s]|ちょっと|待って(?:よ|[！!])?|返事して(?:よ|[！!])?|どこ行く|行こう(?:よ|[！!])?|逃がさない|教えて(?:よ|[！!])?|助けて(?:よ|[！!])?|やめて|行かないで|見てよ|聞いてよ|ちょうだい|なさい|てくれ|てよ[！!]|「|『)""",
        RegexOption.IGNORE_CASE
    )

    private val INNER_MONOLOGUE_INDICATORS_REGEX = Regex(
        """(?:なんてことだ|なんてこった|なんということだ|なんという|なんて…|…なんて|どうすれば(?:いい)?|どうしよう|どうしたら|どうして…|なぜ…|落ち着け|冷静にな|しっかりしろ|焦るな|息が苦しい|胸が苦しい|胸が痛い|心臓が|動けない|体が動かない|たら終わりだ|ば終わりだ|逃げたら|終わりだ…|おしまいだ|もう終わりだ|あいつが来るなんて|あいつが|あいつ…|あいつは|あいつめ|アイツが|アイツ…|アイツは|アイツめ|あの男が|あの女が|あの野郎|奴が|奴…|ヤツが|ヤツ…|(?:ダメ|だめ|無理|むり)(?:だ)?(?:…|\.{2,})|もう(?:ダメ|だめ|無理|むり)|(?:くそ|クソ)(?:っ)?(?:…|\.{2,})|(?:ちくしょう|チクショウ)(?:…|\.{2,})|(?:そんな|まさか)(?:バカな|馬鹿な)?(?:…|\.{2,})|嘘だろ…|うそだろ…|信じられない…|信じらんない…|マズい…|まずい…|ヤバい…|やばい…|気がする|思えてならない|(?:んだ|のだ|はずだ|わけにはいかない|ちゃダメだ|てはいけない|なきゃ|かもしれない|に違いない|じゃないか|ってことか|ということか)(?:…|\.{2,}|!)|\b(?:what (?:the|is happening|should I do|am I doing)|damn it|calm down|I can't breathe|if I (?:run|stop)|it's (?:over|impossible|no use)|no way|impossible|what's going on|stay calm)\b|(?:怎么会|怎么办|冷静下来|冷静点|呼吸好困难|呼吸困难|要是逃跑|就完了|完蛋了|可恶|怎么可能|难以置信|不行了|办不到))""",
        RegexOption.IGNORE_CASE
    )

    fun isInnerMonologue(text: String): Boolean {
        val clean = stripBubbleTags(text).trim()
        if (clean.isEmpty()) return false

        // Japanese/comic parenthesized thoughts: （...） or (...)
        val trimmedParen = clean.trim(' ', '\t', '…', '.', '！', '!', '？', '。')
        if ((trimmedParen.startsWith("（") && trimmedParen.endsWith("）")) ||
            (trimmedParen.startsWith("(") && trimmedParen.endsWith(")"))
        ) {
            if (!clean.contains("「") && !clean.contains("『")) {
                return true
            }
        }

        // Check if monologue indicators match
        val hasMonologueMatch = INNER_MONOLOGUE_INDICATORS_REGEX.containsMatchIn(clean)
        if (!hasMonologueMatch) return false

        // If dialogue markers are strong, prioritize dialogue unless monologue match is dominant
        val hasDialogueMatch = DIALOGUE_INDICATORS_REGEX.containsMatchIn(clean)
        if (hasDialogueMatch) {
            return false
        }

        return true
    }

    fun isThoughtBubble(bubbleType: BubbleType? = null, text: String = ""): Boolean {
        if (bubbleType != null) {
            if (bubbleType == BubbleType.NARRATIVE || bubbleType.name.equals("THOUGHT", ignoreCase = true)) {
                return true
            }
        }
        return isInnerMonologue(text)
    }

    fun hasBubbleTag(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val s = trimmed.replace(Regex("""^(?:\*{1,3})?\d+[.):\-–—]?\s*(?:\*{1,3})?\s*"""), "")
        return s.startsWith("[THOẠI", ignoreCase = true) ||
               s.startsWith("[THOAI", ignoreCase = true) ||
               s.startsWith("[NỘI TÂM", ignoreCase = true) ||
               s.startsWith("[NOI TAM", ignoreCase = true) ||
               s.startsWith("[NGOÀI", ignoreCase = true) ||
               s.startsWith("[NGOAI", ignoreCase = true) ||
               s.startsWith("【THOẠI", ignoreCase = true) ||
               s.startsWith("【THOAI", ignoreCase = true) ||
               s.startsWith("【NỘI TÂM", ignoreCase = true) ||
               s.startsWith("【NOI TAM", ignoreCase = true) ||
               s.startsWith("［THOẠI", ignoreCase = true) ||
               s.startsWith("［THOAI", ignoreCase = true) ||
               s.startsWith("［NỘI TÂM", ignoreCase = true) ||
               s.startsWith("［NOI TAM", ignoreCase = true) ||
               BUBBLE_TAG_REGEX.find(s)?.range?.first == 0
    }

    fun formatBubbleLabel(
        bubbleType: BubbleType,
        text: String = "",
        relationship: String = "",
        innerPronouns: String = "",
        bubbleDistinction: Boolean = true
    ): String {
        if (!bubbleDistinction) return ""
        val isThought = isThoughtBubble(bubbleType, text)
        return when {
            bubbleType == BubbleType.OUT -> "[NGOÀI]"
            isThought -> if (innerPronouns.isNotBlank() || relationship.isNotBlank()) {
                buildInnerThoughtTag(innerPronouns, relationship)
            } else {
                "[NỘI TÂM]"
            }
            else -> if (relationship.isNotBlank()) {
                buildDialogueTag(relationship)
            } else {
                "[THOẠI]"
            }
        }
    }

    fun tagInputLine(
        text: String,
        bubbleType: BubbleType? = null,
        relationship: String? = null,
        innerPronouns: String? = null,
        bubbleDistinction: Boolean = true
    ): String {
        val trimmed = text.trim()
        if (!bubbleDistinction) {
            if (!hasBubbleTag(trimmed)) return trimmed
            var s = trimmed
            var guard = 0
            while (hasBubbleTag(s) && guard < 5) {
                val next = s.replace(BUBBLE_TAG_REGEX, "").trim()
                if (next == s) break
                s = next
                guard++
            }
            return s
        }
        if (hasBubbleTag(trimmed)) return trimmed

        val isOut = bubbleType == BubbleType.OUT
        if (isOut) return "[NGOÀI] $trimmed"

        val isThought = isThoughtBubble(bubbleType, trimmed)
        val rel = relationship?.trim() ?: ""
        val inner = innerPronouns?.trim() ?: ""

        val tag = if (isThought) {
            if (inner.isNotEmpty() || rel.isNotEmpty()) {
                buildInnerThoughtTag(inner.ifEmpty { null }, rel.ifEmpty { null })
            } else {
                "[NỘI TÂM]"
            }
        } else {
            if (rel.isNotEmpty()) {
                buildDialogueTag(rel)
            } else {
                "[THOẠI]"
            }
        }
        return "$tag $trimmed"
    }

    fun formatNumberedLines(
        texts: List<String>,
        bubbleTypes: List<BubbleType>? = null,
        relationship: String? = null,
        innerPronouns: String? = null,
        bubbleDistinction: Boolean = true
    ): String {
        val sb = StringBuilder()
        texts.forEachIndexed { i, text ->
            val bType = bubbleTypes?.getOrNull(i)
            val tagged = tagInputLine(
                text,
                bubbleType = bType,
                relationship = relationship,
                innerPronouns = innerPronouns,
                bubbleDistinction = bubbleDistinction
            )
            sb.append("${i + 1}. $tagged\n")
        }
        return sb.toString().trimEnd()
    }

    fun stripBubbleTags(text: String): String {
        var s = text
        var changed = true
        var count = 0
        while (changed && count < 5) {
            val before = s
            s = s.replace(BUBBLE_TAG_REGEX, "")
            s = s.replace(BUBBLE_TAG_UNBRACKETED_REGEX, "")
            s = s.replace(Regex("""^\s*[:\-–—*]+\s*"""), "")
            changed = (s != before)
            count++
        }
        return s.trim()
    }

    private val NUMBERED_LINE_REGEX = Regex("""^(?:\*{0,2})(\d+)[.):\s*]\s*(.+)""")
    // Dòng markdown/JSON không phải bản dịch: bắt đầu bằng #, *, -, [, {
    private val SKIP_LINE_REGEX = Regex("""^[#*\-\[{\]},"`]+""")

    /**
     * Parse response dạng numbered list ("1. ...", "2. ...").
     * Dùng cho Groq và fallback của Gemini.
     */
    fun parseNumberedLines(response: String, count: Int): List<String> {
        val results = Array(count) { "" }
        var lastIndex = -1
        // Detect if model used 0-based indexing (first matched number is 0).
        // Groq/Llama occasionally starts from 0 despite instructions to use 1-based.
        var baseOffset: Int? = null

        for (line in response.trim().lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            val strippedPreTag = stripBubbleTags(trimmed)
            val match = NUMBERED_LINE_REGEX.find(trimmed) ?: NUMBERED_LINE_REGEX.find(strippedPreTag)
            if (match != null) {
                val num = match.groupValues[1].toIntOrNull() ?: continue
                if (baseOffset == null) baseOffset = if (num == 0) 0 else 1
                val index = num - baseOffset
                if (index in 0 until count) {
                    results[index] = stripBubbleTags(match.groupValues[2].trim())
                    lastIndex = index
                }
            } else if (lastIndex >= 0 && !SKIP_LINE_REGEX.containsMatchIn(trimmed)) {
                results[lastIndex] = stripBubbleTags(results[lastIndex] + " " + trimmed)
            }
        }

        // Fallback: lấy các dòng có nội dung thực, bỏ qua dòng markdown/JSON
        if (results.all { it.isEmpty() }) {
            response.trim().lines()
                .map { it.trim() }
                .filter { it.isNotBlank() && !SKIP_LINE_REGEX.containsMatchIn(it) }
                .forEachIndexed { i, line -> if (i < count) results[i] = stripBubbleTags(line) }
        }

        return results.toList()
    }

    /** Prefix quan hệ nhân vật nếu được cài đặt. */
    fun relationshipPrefix(relationship: String): String =
        if (relationship.isNotBlank()) "Quan hệ nhân vật trong cảnh này: $relationship\n\n" else ""

    private const val RULE0_NO_BUBBLE_EN = """0. CONTEXT-BASED TONE (no bubble labels):
   - Infer from context whether each line is direct dialogue ("I / you"), internal monologue ("I/me/my"), or narration. Do NOT assume outside text is always narration."""

    private const val RULE0_NO_BUBBLE_VN = """0. TỰ PHÂN LOẠI NGỮ CẢNH (không có nhãn loại bóng):
   - Tự suy luận theo ngữ cảnh đâu là thoại trực tiếp, nội tâm hay dẫn truyện. KHÔNG mặc định text ngoài bóng là dẫn truyện.
   - Thoại trực tiếp: dùng quan hệ được cung cấp (hoặc tự nhiên theo ngữ cảnh: cậu-tớ, mày-tao, tôi-bạn; anh-em chỉ khi tình cảm/tuổi tác rõ).
   - Nội tâm/tự sự: dùng đại từ tự sự ("tôi/mình", người lớn hơn "ông ấy/bà ấy/dì ấy...", nhỏ hơn "thằng bé/con bé/nó...", hoặc xưng hô nội tâm được cung cấp), TUYỆT ĐỐI KHÔNG dùng "anh - em"."""

    private val RULE0_SECTION_REGEX = Regex("""0\.\s+(?:BUBBLE LABELS|NHÃN BÓNG THOẠI)[\s\S]*?(?=\n\n1\.)""")

    private fun adaptPromptWithoutBubbleDistinction(prompt: String, target: TargetLanguage): String {
        val rule0Replacement = if (target != TargetLanguage.VIETNAMESE) RULE0_NO_BUBBLE_EN else RULE0_NO_BUBBLE_VN
        var adapted = RULE0_SECTION_REGEX.replaceFirst(prompt, Regex.escapeReplacement(rule0Replacement))
        if (target == TargetLanguage.VIETNAMESE) {
            adapted = adapted
                .replace(
                    """   - XƯNG HÔ ĐỐI THOẠI & XƯNG HÔ NỘI TÂM: tuân thủ tuyệt đối nhãn [THOẠI | XƯNG HÔ: ...] / [NỘI TÂM | XƯNG HÔ: ...] ở Rule 0 (nội tâm ghi đè đối thoại).""",
                    """   - XƯNG HÔ ĐỐI THOẠI & XƯNG HÔ NỘI TÂM: áp dụng đúng quan hệ/xưng hô được cung cấp; nội tâm/tự sự dùng đại từ tự sự (ghi đè đối thoại)."""
                )
                .replace("(chỉ áp dụng cho [THOẠI] ", "(chỉ áp dụng cho lời thoại trực tiếp ")
        }
        return adapted
    }

    private fun adaptGenericTargetPrompt(template: String, target: TargetLanguage): String {
        if (target == TargetLanguage.ENGLISH) return template
        val name = target.promptName
        val code = target.shortCode
        return template
            .replace("EN→TARGET", "EN→$code")
            .replace("JP→EN", "JP→$code")
            .replace("CN→EN", "CN→$code")
            .replace("TARGET_LANGUAGE", name)
            .replace("1. OUTPUT: English only.", "1. OUTPUT: $name only.")
            .replace("Natural manga/manhua English", "Natural manga/manhua $name")
            .replace("Natural manga English", "Natural manga $name")
            .replace(
                "5. 18+ VOCAB (natural, NOT clinical):",
                "5. 18+ VOCAB (translate into natural, uncensored $name equivalents of these meanings, NOT clinical):"
            )
            .replace(
                "4. 18+ VOCAB (natural, NOT clinical):",
                "4. 18+ VOCAB (translate into natural, uncensored $name equivalents of these meanings, NOT clinical):"
            )
    }

    fun selectPrompt(
        source: com.mangatranslator.ocr.SourceLanguage,
        target: TargetLanguage,
        bubbleDistinction: Boolean = true
    ): String {
        val raw = when {
            target != TargetLanguage.VIETNAMESE -> {
                val baseTemplate = when (source) {
                    com.mangatranslator.ocr.SourceLanguage.CHINESE -> SYSTEM_PROMPT_CN_EN
                    com.mangatranslator.ocr.SourceLanguage.ENGLISH -> SYSTEM_PROMPT_EN_GENERIC
                    else                                           -> SYSTEM_PROMPT_JP_EN
                }
                adaptGenericTargetPrompt(baseTemplate, target)
            }
            source == com.mangatranslator.ocr.SourceLanguage.ENGLISH -> SYSTEM_PROMPT_EN
            source == com.mangatranslator.ocr.SourceLanguage.CHINESE -> SYSTEM_PROMPT_CN
            else                                                     -> SYSTEM_PROMPT
        }
        return if (bubbleDistinction) raw else adaptPromptWithoutBubbleDistinction(raw, target)
    }

    fun batchInstruction(
        count: Int,
        target: TargetLanguage,
        jsonObjectWrapper: Boolean = false
    ): String = if (target == TargetLanguage.VIETNAMESE) {
        if (jsonObjectWrapper) {
            "Dịch $count đoạn sang tiếng Việt. Trả JSON object {\"t\": [\"...\"]} có ĐÚNG $count phần tử 1-to-1 theo thứ tự; không bỏ, không gộp (không dịch được để \"\")."
        } else {
            "Dịch $count đoạn sang tiếng Việt. Trả JSON array có ĐÚNG $count phần tử 1-to-1 theo thứ tự; không bỏ, không gộp (không dịch được để \"\")."
        }
    } else {
        val langName = target.promptName
        if (jsonObjectWrapper) {
            "Translate $count items to $langName. IMPORTANT: Return JSON object {\"t\": [\"item1\", \"item2\", ...]} with EXACTLY $count elements in order. Never merge items — empty string \"\" for untranslatable."
        } else {
            "Translate $count items to $langName. IMPORTANT: Return JSON array with EXACTLY $count elements in order. Never merge items — empty string \"\" for untranslatable."
        }
    }

    /** Instruction appended to system prompt when thinking mode is ON (non-Gemini clients). */
    const val THINKING_INSTRUCTION = "\n\nIMPORTANT: Before translating, think step by step internally about context, character relationships, tone, and nuance. Reason carefully about ambiguous words and idioms. Then output ONLY the final translation in the required JSON format — do NOT include your reasoning in the response."

    fun buildSystemPrompt(
        source: com.mangatranslator.ocr.SourceLanguage,
        target: TargetLanguage,
        relationship: String = "",
        thinkingMode: Boolean = false,
        requireJsonObject: Boolean = false,
        bubbleDistinction: Boolean = true,
        innerPronouns: String = ""
    ): String {
        val base = selectPrompt(source, target, bubbleDistinction = bubbleDistinction)
        val rel = relationship.trim()
        val relPart = if (target != TargetLanguage.VIETNAMESE) {
            val enRel = if (bubbleDistinction) NO_RELATIONSHIP_INSTRUCTION_EN else NO_RELATIONSHIP_INSTRUCTION_EN_NO_BUBBLE
            if (target == TargetLanguage.ENGLISH) enRel else enRel.replace("English", target.promptName)
        } else if (rel.isNotBlank()) {
            buildRelationshipInstruction(
                rel,
                target,
                bubbleDistinction = bubbleDistinction,
                innerPronouns = innerPronouns
            )
        } else {
            if (bubbleDistinction) NO_RELATIONSHIP_INSTRUCTION else NO_RELATIONSHIP_INSTRUCTION_NO_BUBBLE
        }
        var prompt = "$base\n\n$relPart"
        val cleanInner = innerPronouns.trim()
        if (!bubbleDistinction && target == TargetLanguage.VIETNAMESE && rel.isBlank() && cleanInner.isNotEmpty()) {
            prompt += "\nXưng hô nội tâm (khi suy nghĩ/tự sự): $cleanInner"
        }
        if (thinkingMode) prompt += THINKING_INSTRUCTION
        if (requireJsonObject) prompt += "\nYou must output a valid JSON object."
        return prompt
    }

    fun buildUserPrompt(
        texts: List<String>,
        target: TargetLanguage,
        relationship: String = "",
        innerPronouns: String = "",
        jsonObjectWrapper: Boolean = false,
        bubbleDistinction: Boolean = true
    ): String {
        val sb = StringBuilder()
        sb.append(batchInstruction(texts.size, target, jsonObjectWrapper = jsonObjectWrapper)).append("\n\n")
        val effRel = if (target != TargetLanguage.VIETNAMESE) "" else relationship
        val effInner = if (target != TargetLanguage.VIETNAMESE) "" else innerPronouns
        texts.forEachIndexed { i, text ->
            val tagged = tagInputLine(
                text,
                relationship = effRel,
                innerPronouns = effInner,
                bubbleDistinction = bubbleDistinction
            )
            sb.append("${i + 1}. $tagged\n")
        }
        return sb.toString()
    }

    fun stripThinkingTags(content: String): String {
        var s = content.replace(Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE), "")
        val openIdx = s.indexOf("<think>", ignoreCase = true)
        if (openIdx >= 0) {
            s = s.substring(0, openIdx)
        }
        return s.trim()
    }

    fun parseJsonResponse(content: String, count: Int): List<String> {
        val cleanedContent = stripThinkingTags(content)
        return try {
            val trimmed = cleanedContent
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            if (trimmed.startsWith("[")) {
                val arr = org.json.JSONArray(trimmed)
                List(count) { i -> if (i < arr.length()) stripBubbleTags(arr.optString(i, "")) else "" }
            } else {
                val json = org.json.JSONObject(trimmed)
                val arr = when {
                    json.has("t") -> json.getJSONArray("t")
                    json.has("translations") -> json.getJSONArray("translations")
                    else -> json.getJSONArray(json.keys().next())
                }
                List(count) { i -> if (i < arr.length()) stripBubbleTags(arr.optString(i, "")) else "" }
            }
        } catch (_: Exception) {
            parseNumberedLines(cleanedContent, count)
        }
    }
}
