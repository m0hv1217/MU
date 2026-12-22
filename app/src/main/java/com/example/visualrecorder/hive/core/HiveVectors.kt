package com.example.visualrecorder.hive.core

/**
 * 内嵌 HiveLink v0.3 附录 F 测试向量与 JCS 边界用例。
 * 向量由 Assistant/hive/vectors 原样复制（仅测试用，不得用于正式运行）。
 */
object HiveVectors {
    data class JcsCase(val name: String, val inputB64: String, val expectedB64: String)
    data class JcsRejectCase(val name: String, val input: String)

    const val TEST_PUB_FP = "sha256:faa470e01a46b2d836fe7ef4f541b155560524a98cffbdebaaf171aedb17c489"
    const val CAPS_DIGEST = "sha256:accdfcd1b6b35f9a6f520318976f04d0434ab3eefcfbc0ccb1eca936e1f83260"
    const val SIG_INPUT_SHA256 = "0b21f89f094c3f989c3bd2d11957a4caabe8139dd8d64905f9e7e1e2b3032b2d"
    const val SAS_EXPECTED = "49A0-1CB0"
    const val SAS_A_NODE_ID = "6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01"
    const val SAS_B_NODE_ID = "0a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
    const val SAS_A_FP = TEST_PUB_FP
    const val SAS_B_FP = "sha256:cdfd13b9a58aa1bfddea2c955db8755cd1094f19c9a2bb9611d02f7e70c5fc97"
    const val SAS_NONCE_A = "00112233445566778899aabbccddeeff"
    const val SAS_NONCE_B = "ffeeddccbbaa99887766554433221100"
    const val SAS_PAIR_ID = "c2a1f0e3-5b6d-4a7c-8e9f-0a1b2c3d4e5f"

    const val STATEMENT_JSON_B64 = "ewogICJvcmlnaW5fbm9kZV9pZCI6ICI2ZjFjMmI4YS00ZTVkLTRjMWEtOWIyZS03YTNkNWM4ZTlmMDEiLAogICJib290X2lkIjogIjliN2U1ZDNjMWEyZjRlNmQ4YzBiMmE0ZjZlOGQwYzJiIiwKICAiY291bnRlciI6IDcsCiAgIm5hbWUiOiAi5a6i5Y6F55qE5omL5py6IiwKICAibm9kZV9zdGF0dXMiOiAicmVhZHkiLAogICJjYXBzX2RpZ2VzdCI6ICJzaGEyNTY6YWNjZGZjZDFiNmIzNWY5YTZmNTIwMzE4OTc2ZjA0ZDA0MzRhYjNlZWZjZmJjMGNjYjFlY2E5MzZlMWY4MzI2MCIsCiAgImNhcHNfc2NoZW1hX3ZlcnNpb24iOiAxLAogICJjYXBzX3JldmlzaW9uIjogMywKICAiaXNzdWVkX2F0IjogMTc5NzQwMDAwMDAwMCwKICAiZXhwaXJlc19hdCI6IDE3OTc0MDAzMDAwMDAsCiAgImtleV92ZXJzaW9uIjogMQp9"
    const val STATEMENT_CANON_B64 = "eyJib290X2lkIjoiOWI3ZTVkM2MxYTJmNGU2ZDhjMGIyYTRmNmU4ZDBjMmIiLCJjYXBzX2RpZ2VzdCI6InNoYTI1NjphY2NkZmNkMWI2YjM1ZjlhNmY1MjAzMTg5NzZmMDRkMDQzNGFiM2VlZmNmYmMwY2NiMWVjYTkzNmUxZjgzMjYwIiwiY2Fwc19yZXZpc2lvbiI6MywiY2Fwc19zY2hlbWFfdmVyc2lvbiI6MSwiY291bnRlciI6NywiZXhwaXJlc19hdCI6MTc5NzQwMDMwMDAwMCwiaXNzdWVkX2F0IjoxNzk3NDAwMDAwMDAwLCJrZXlfdmVyc2lvbiI6MSwibmFtZSI6IuWuouWOheeahOaJi+acuiIsIm5vZGVfc3RhdHVzIjoicmVhZHkiLCJvcmlnaW5fbm9kZV9pZCI6IjZmMWMyYjhhLTRlNWQtNGMxYS05YjJlLTdhM2Q1YzhlOWYwMSJ9"
    const val SIG_INPUT_B64 = "aGl2ZWxpbmstbm9kZS1zdGF0ZW1lbnQtdjAKeyJib290X2lkIjoiOWI3ZTVkM2MxYTJmNGU2ZDhjMGIyYTRmNmU4ZDBjMmIiLCJjYXBzX2RpZ2VzdCI6InNoYTI1NjphY2NkZmNkMWI2YjM1ZjlhNmY1MjAzMTg5NzZmMDRkMDQzNGFiM2VlZmNmYmMwY2NiMWVjYTkzNmUxZjgzMjYwIiwiY2Fwc19yZXZpc2lvbiI6MywiY2Fwc19zY2hlbWFfdmVyc2lvbiI6MSwiY291bnRlciI6NywiZXhwaXJlc19hdCI6MTc5NzQwMDMwMDAwMCwiaXNzdWVkX2F0IjoxNzk3NDAwMDAwMDAwLCJrZXlfdmVyc2lvbiI6MSwibmFtZSI6IuWuouWOheeahOaJi+acuiIsIm5vZGVfc3RhdHVzIjoicmVhZHkiLCJvcmlnaW5fbm9kZV9pZCI6IjZmMWMyYjhhLTRlNWQtNGMxYS05YjJlLTdhM2Q1YzhlOWYwMSJ9"
    const val SIG_DER_B64 = "MEYCIQDAfWdT8tqSoejoshOVoPb2XffqWtoJ5of9foReRmSPFwIhAPJL/fOIj1YqdUJiuIH/ZB6hWmxCaYy2iWiB+0HJXOHI"
    const val TEST_PUB_DER_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAERxXyWvRlb3LptyucRdd76HDFN8a6Yc4L4Fokh07tzGs2EuCDkdoWZsT6zLdVJ/fZj8EfMGVxT8cBU1NBpEU88g=="
    const val TEST_PUB_B_DER_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEN4BBCGEzSVpDFWES/D1PUKu1Tnh08B04NQ+etyOaAqa0EDCjnO5Sb7vObr0RIPrusX0V+z8Jc1VfUa6ErFRNZQ=="
    const val CAPS_JSON_B64 = "ewogICJjYXBzX3NjaGVtYV92ZXJzaW9uIjogMSwKICAiY2Fwc19yZXZpc2lvbiI6IDMsCiAgInNlcnZpY2VzIjogewogICAgInZpc2lvbi5jYW1lcmEiOiB7CiAgICAgICJzdGF0ZSI6ICJhdmFpbGFibGUiLAogICAgICAicmVzb2x1dGlvbnMiOiBbCiAgICAgICAgWwogICAgICAgICAgMTkyMCwKICAgICAgICAgIDEwODAKICAgICAgICBdLAogICAgICAgIFsKICAgICAgICAgIDEyODAsCiAgICAgICAgICA3MjAKICAgICAgICBdCiAgICAgIF0sCiAgICAgICJjYW5fc3RyZWFtIjogdHJ1ZSwKICAgICAgIm1heF9zdHJlYW1zIjogMQogICAgfSwKICAgICJ2aXNpb24ucGVyc29uLmNvdW50IjogewogICAgICAic3RhdGUiOiAiYXZhaWxhYmxlIiwKICAgICAgIm1vZGVsIjogInlvbG92OG4iCiAgICB9LAogICAgInZpc2lvbi5mYWNlLmRldGVjdCI6IHsKICAgICAgInN0YXRlIjogImF2YWlsYWJsZSIsCiAgICAgICJtb2RlbCI6ICJzY3JmZF81MDBtIgogICAgfSwKICAgICJ2aXNpb24uZmFjZS5yZWNvZ25pemUiOiB7CiAgICAgICJzdGF0ZSI6ICJkZWdyYWRlZCIsCiAgICAgICJyZWFzb24iOiAi5Lq66IS45qih5Z6L5paH5Lu257y65aSxIiwKICAgICAgImRpbSI6IDUxMgogICAgfSwKICAgICJhdWRpby5taWMiOiB7CiAgICAgICJzdGF0ZSI6ICJhdmFpbGFibGUiLAogICAgICAicmF0ZSI6IDE2MDAwLAogICAgICAiY2hhbm5lbHMiOiAxLAogICAgICAibWF4X3NlY29uZHMiOiAzMDAKICAgIH0sCiAgICAiYXVkaW8uc3BlYWtlci52ZXJpZnkiOiB7CiAgICAgICJzdGF0ZSI6ICJ1bmF2YWlsYWJsZSIsCiAgICAgICJyZWFzb24iOiAi5aOw57q55qih5Z6L5pyq5a6J6KOFIiwKICAgICAgImRpbSI6IDE5MgogICAgfSwKICAgICJ1aS5kaXNwbGF5IjogewogICAgICAic3RhdGUiOiAiYXZhaWxhYmxlIiwKICAgICAgInNpemUiOiBbCiAgICAgICAgMTQ0MCwKICAgICAgICAzMjAwCiAgICAgIF0sCiAgICAgICJub3RpZmljYXRpb25zIjogdHJ1ZQogICAgfQogIH0sCiAgImxpbWl0cyI6IHsKICAgICJjcHVfcGN0X21heCI6IDUwCiAgfQp9"
    const val CAPS_CANON_B64 = "eyJjYXBzX3JldmlzaW9uIjozLCJjYXBzX3NjaGVtYV92ZXJzaW9uIjoxLCJsaW1pdHMiOnsiY3B1X3BjdF9tYXgiOjUwfSwic2VydmljZXMiOnsiYXVkaW8ubWljIjp7ImNoYW5uZWxzIjoxLCJtYXhfc2Vjb25kcyI6MzAwLCJyYXRlIjoxNjAwMCwic3RhdGUiOiJhdmFpbGFibGUifSwiYXVkaW8uc3BlYWtlci52ZXJpZnkiOnsiZGltIjoxOTIsInJlYXNvbiI6IuWjsOe6ueaooeWei+acquWuieijhSIsInN0YXRlIjoidW5hdmFpbGFibGUifSwidWkuZGlzcGxheSI6eyJub3RpZmljYXRpb25zIjp0cnVlLCJzaXplIjpbMTQ0MCwzMjAwXSwic3RhdGUiOiJhdmFpbGFibGUifSwidmlzaW9uLmNhbWVyYSI6eyJjYW5fc3RyZWFtIjp0cnVlLCJtYXhfc3RyZWFtcyI6MSwicmVzb2x1dGlvbnMiOltbMTkyMCwxMDgwXSxbMTI4MCw3MjBdXSwic3RhdGUiOiJhdmFpbGFibGUifSwidmlzaW9uLmZhY2UuZGV0ZWN0Ijp7Im1vZGVsIjoic2NyZmRfNTAwbSIsInN0YXRlIjoiYXZhaWxhYmxlIn0sInZpc2lvbi5mYWNlLnJlY29nbml6ZSI6eyJkaW0iOjUxMiwicmVhc29uIjoi5Lq66IS45qih5Z6L5paH5Lu257y65aSxIiwic3RhdGUiOiJkZWdyYWRlZCJ9LCJ2aXNpb24ucGVyc29uLmNvdW50Ijp7Im1vZGVsIjoieW9sb3Y4biIsInN0YXRlIjoiYXZhaWxhYmxlIn19fQ=="

    val JCS_CASES = listOf(
        JcsCase("emoji_vs_e000_keys", "eyLwn5iAIjoxLCLugIAiOjJ9", "eyLwn5iAIjoxLCLugIAiOjJ9"),
        JcsCase("control_escapes", "eyJzIjoiQVxiQlxmQ1xuRFxyRVx0RiJ9", "eyJzIjoiQVxiQlxmQ1xuRFxyRVx0RiJ9"),
        JcsCase("empty_object", "e30=", "e30="),
        JcsCase("empty_array", "W10=", "W10="),
        JcsCase("nested_mixed", "eyJ6IjpbeyJiIjoxLCJhIjoyfSxbXSx7fV0sImEiOnsiYyI6bnVsbCwiYiI6dHJ1ZSwiYSI6ZmFsc2V9fQ==", "eyJhIjp7ImEiOmZhbHNlLCJiIjp0cnVlLCJjIjpudWxsfSwieiI6W3siYSI6MiwiYiI6MX0sW10se31dfQ=="),
        JcsCase("max_safe_int", "eyJtYXgiOjkwMDcxOTkyNTQ3NDA5OTF9", "eyJtYXgiOjkwMDcxOTkyNTQ3NDA5OTF9"),
        JcsCase("min_safe_int", "eyJtaW4iOi05MDA3MTk5MjU0NzQwOTkxfQ==", "eyJtaW4iOi05MDA3MTk5MjU0NzQwOTkxfQ=="),
        JcsCase("chinese_keys", "eyLkuK0iOjEsIvCggIAiOjIsImEiOjN9", "eyJhIjozLCLkuK0iOjEsIvCggIAiOjJ9"),
        JcsCase("slash_quotes", "eyJzIjoiYS9iXFxjXCJkIn0=", "eyJzIjoiYS9iXFxjXCJkIn0="),
        JcsCase("controls_00_1f", "eyJjIjoiXHUwMDAwXHUwMDFmIn0=", "eyJjIjoiXHUwMDAwXHUwMDFmIn0="),
        JcsCase("numbers", "eyJ6IjowLCJvIjoxLCJuIjotMSwiZiI6NDJ9", "eyJmIjo0MiwibiI6LTEsIm8iOjEsInoiOjB9"),
        JcsCase("bool_null", "W3RydWUsZmFsc2UsbnVsbF0=", "W3RydWUsZmFsc2UsbnVsbF0="),
        JcsCase("e000_vs_fffd", "eyJcdWUwMDAiOjEsIlx1ZmZmZCI6MiwiXHUwMDdmIjozfQ==", "eyJ/IjozLCLugIAiOjEsIu+/vSI6Mn0="),
        JcsCase("control_keys", "eyJcdTAwMDEiOjEsIlx1MDAwMCI6Mn0=", "eyJcdTAwMDAiOjIsIlx1MDAwMSI6MX0="),
        JcsCase("whitespace_input", "IHsgImIiIDogMiAsICJhIiA6IFsgMSAsIDIgXSB9IA==", "eyJhIjpbMSwyXSwiYiI6Mn0="),
        JcsCase("chinese_value", "eyJuYW1lIjoi5a6i5Y6F55qE5omL5py6IiwibiI6N30=", "eyJuIjo3LCJuYW1lIjoi5a6i5Y6F55qE5omL5py6In0="),
        JcsCase("empty_key", "eyIiOjEsImEiOjJ9", "eyIiOjEsImEiOjJ9"),
        JcsCase("dup_absent_unicode_norm", "eyLDqSI6MSwiZVx1MDMwMSI6Mn0=", "eyJlzIEiOjIsIsOpIjoxfQ=="),
        JcsCase("max_depth_small", "W1tbW1sxXV1dXV0=", "W1tbW1sxXV1dXV0="),
    )

    val JCS_REJECT_CASES = listOf(
        JcsRejectCase("float", "{\"x\":1.5}"),
        JcsRejectCase("dup_key", "{\"a\":1,\"a\":2}"),
        JcsRejectCase("nan", "{\"x\":NaN}"),
        JcsRejectCase("too_big", "{\"x\":9007199254740992}"),
        JcsRejectCase("unpaired_surrogate", "{\"x\":\"\\ud800\"}"),
    )
}
