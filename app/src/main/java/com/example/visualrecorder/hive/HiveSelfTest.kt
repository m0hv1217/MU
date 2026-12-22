package com.example.visualrecorder.hive

import com.example.visualrecorder.hive.android.HiveHttpCodec
import com.example.visualrecorder.hive.core.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * 纯 JVM 自测（classpath 只有 kotlin-stdlib + mainClasses）。
 * 覆盖 AC-B2 附录 F 向量、JCS 边界用例、声明/节点表、counter、caps revision、
 * 配对状态机（时钟注入）、会话/重连、存储原子性与 X.509 证书。
 */
object HiveSelfTest {
    private var pass = 0
    private var fail = 0

    private fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) {
            pass++
        } else {
            fail++
            println("FAIL: $name${if (detail.isBlank()) "" else " ($detail)"}")
        }
    }

    private fun checkEq(name: String, expected: Any?, actual: Any?) {
        check(name, expected == actual, "expected=$expected actual=$actual")
    }

    private fun checkBytes(name: String, expected: ByteArray, actual: ByteArray) {
        val ok = expected.contentEquals(actual)
        check(name, ok, "len expected=${expected.size} actual=${actual.size}")
    }

    private fun expectHiveError(name: String, status: Int, block: () -> Unit) {
        try {
            block()
            check(name, false, "没有抛出 HiveException")
        } catch (e: HiveException) {
            check(name, e.status == status, "expected status $status actual ${e.status}/${e.code}: ${e.message}")
        } catch (t: Throwable) {
            check(name, false, "抛出了 ${t::class.java.simpleName}: ${t.message}")
        }
    }

    private fun expectThrows(name: String, block: () -> Unit) {
        try {
            block()
            check(name, false, "没有抛出异常")
        } catch (_: Throwable) {
            check(name, true)
        }
    }

    private fun b64(text: String): ByteArray = Base64.getDecoder().decode(text)
    private fun b64s(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private class KeyMaterial(val pair: KeyPair, val priv: PrivateKey, val pubB64: String, val fp: String, val certPem: String)

    private fun makeKey(nodeId: String, fixedNow: Long = 1_797_400_000_000L): KeyMaterial {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        val pair = gen.generateKeyPair()
        val pubB64 = b64s(pair.public.encoded)
        val fp = HiveCrypto.spkiFingerprint(pair.public.encoded)
        val certDer = HiveCrypto.buildSelfSignedCertificateDer(
            pair.private, pair.public.encoded, HiveCrypto.defaultCertSpec(nodeId, fixedNow)
        )
        return KeyMaterial(pair, pair.private, pubB64, fp, HiveCrypto.certPemFromDer(certDer))
    }

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            testVectorsAndJcs()
            testCryptoAndCert()
            testCaps()
            testStatus()
            testProtocol()
            testCounterAndStore()
            testStatementsAndTable()
            testNodePersistence()
            testCapsMerge()
            testPairing()
            testSessionAndBackoff()
            testOps()
        } catch (t: Throwable) {
            fail++
            println("FAIL: 未捕获异常 ${t::class.java.name}: ${t.message}")
            t.printStackTrace(System.out)
        }
        println("HIVE SELFTEST PASS=$pass FAIL=$fail")
        if (fail > 0) kotlin.system.exitProcess(1)
    }
    private fun testVectorsAndJcs() {
        // ---- 附录 F：11 字段规范字节 360B ----
        val stmtJsonText = b64(HiveVectors.STATEMENT_JSON_B64).toString(Charsets.UTF_8)
        val stmtMap = HiveJson.asMap(HiveJson.parse(stmtJsonText)) ?: error("statement.json 不是对象")
        val signedFields = HiveStatements.signedFieldsFrom(stmtMap)
        val canon = HiveJcs.dumps(signedFields)
        val expectedCanon = b64(HiveVectors.STATEMENT_CANON_B64)
        checkEq("statement_canon_len_360", 360, expectedCanon.size)
        checkBytes("statement_canon_exact", expectedCanon, canon)

        // 签名输入 = 域 + 规范字节；SHA-256 与文档一致
        val sigInput = HiveCrypto.STATEMENT_DOMAIN.toByteArray(Charsets.UTF_8) + canon
        checkEq("sig_input_len_387", 387, sigInput.size)
        checkEq("sig_input_sha256", HiveVectors.SIG_INPUT_SHA256, HiveCrypto.sha256Hex(sigInput))
        checkBytes("sig_input_exact", b64(HiveVectors.SIG_INPUT_B64), sigInput)

        // 文档签名用文档公钥验签通过
        val pubDer = b64(HiveVectors.TEST_PUB_DER_B64)
        val pubB64 = b64s(pubDer)
        val pub = HiveCrypto.parsePublicKey(pubDer)
        val sigDer = b64(HiveVectors.SIG_DER_B64)
        checkEq("test_pub_fp", HiveVectors.TEST_PUB_FP, HiveCrypto.spkiFingerprint(pubDer))
        check("doc_signature_verifies", HiveCrypto.verifyBytes(pub, sigDer, sigInput))

        // 篡改/换域/换公钥/非白名单 signature_alg 均被拒
        val tampered = sigInput.copyOf()
        tampered[tampered.size - 2] = (tampered[tampered.size - 2].toInt() xor 0x01).toByte()
        check("doc_signature_tampered_rejected", !HiveCrypto.verifyBytes(pub, sigDer, tampered))
        val wrongDomain = "hivelink-node-statement-v1\n".toByteArray(Charsets.UTF_8) + canon
        check("doc_signature_wrong_domain_rejected", !HiveCrypto.verifyBytes(pub, sigDer, wrongDomain))
        val pubB = HiveCrypto.parsePublicKey(b64(HiveVectors.TEST_PUB_B_DER_B64))
        check("doc_signature_other_pubkey_rejected", !HiveCrypto.verifyBytes(pubB, sigDer, sigInput))

        val fullStatement = LinkedHashMap<String, Any?>()
        fullStatement.putAll(signedFields)
        fullStatement["identity_public_key"] = pubB64
        fullStatement["key_fingerprint"] = HiveVectors.TEST_PUB_FP
        fullStatement["signature_alg"] = HiveCrypto.SIGNATURE_ALG
        fullStatement["signature"] = b64s(sigDer)
        val nowAtIssue = HiveJson.asLong(signedFields["issued_at"]) ?: 0L
        val valid = HiveStatements.validate(fullStatement, null, nowAtIssue)
        check("doc_statement_validate_ok", valid.ok)
        check("doc_statement_signature_valid", valid.signatureValid)
        check("doc_statement_unknown_identity_false", !valid.identityVerified && valid.trustStatus == "unknown")
        checkEq("doc_statement_ttl_cap", 300_000L, valid.ttlMs)

        val badAlg = LinkedHashMap(fullStatement)
        badAlg["signature_alg"] = "rsa-pss-sha256"
        checkEq("statement_alg_whitelist", "unsupported_signature_alg", HiveStatements.validate(badAlg, null, nowAtIssue).reason)

        val badSig = LinkedHashMap(fullStatement)
        badSig["signature"] = b64s(sigDer.copyOf().also { it[10] = (it[10].toInt() xor 0x55).toByte() })
        checkEq("statement_bad_signature", "invalid_signature", HiveStatements.validate(badSig, null, nowAtIssue).reason)

        val badFp = LinkedHashMap(fullStatement)
        badFp["key_fingerprint"] = HiveVectors.SAS_B_FP
        checkEq("statement_fp_self_consistency", "fingerprint_mismatch", HiveStatements.validate(badFp, null, nowAtIssue).reason)

        val expires = HiveJson.asLong(signedFields["expires_at"]) ?: 0L
        checkEq("statement_expired", "expired", HiveStatements.validate(fullStatement, null, expires).reason)

        // ---- 附录 B：能力表向量 655B + digest ----
        val capsObj = HiveJson.asMap(HiveJson.parse(b64(HiveVectors.CAPS_JSON_B64).toString(Charsets.UTF_8)))
            ?: error("caps.json 不是对象")
        val capsCanon = HiveJcs.dumps(capsObj)
        val expectedCapsCanon = b64(HiveVectors.CAPS_CANON_B64)
        checkEq("caps_canon_len_655", 655, expectedCapsCanon.size)
        checkBytes("caps_canon_exact", expectedCapsCanon, capsCanon)
        checkEq("caps_digest_vector", HiveVectors.CAPS_DIGEST, HiveCaps.computeCapsDigest(capsObj))

        // ---- 附录 F：SAS 向量 ----
        val ctx = HivePairContext.build(
            proto = HiveCrypto.PROTO,
            pairId = HiveVectors.SAS_PAIR_ID,
            aNodeId = HiveVectors.SAS_A_NODE_ID,
            bNodeId = HiveVectors.SAS_B_NODE_ID,
            aKeyFingerprint = HiveVectors.SAS_A_FP,
            bKeyFingerprint = HiveVectors.SAS_B_FP,
            nonceA = HiveVectors.SAS_NONCE_A,
            nonceB = HiveVectors.SAS_NONCE_B
        )
        checkEq("sas_vector", HiveVectors.SAS_EXPECTED, HiveCrypto.computeSas(ctx))

        // ---- JCS 边界用例（Python 现算期望字节） ----
        for (c in HiveVectors.JCS_CASES) {
            val inputBytes = b64(c.inputB64)
            val parsed = HiveJson.parse(inputBytes.toString(Charsets.UTF_8))
            val actual = HiveJcs.dumps(parsed)
            checkBytes("jcs_case_${c.name}", b64(c.expectedB64), actual)
        }
        for (c in HiveVectors.JCS_REJECT_CASES) {
            expectThrows("jcs_reject_${c.name}") {
                val value = HiveJcs.loads(c.input)
                HiveJcs.dumps(value)
            }
        }
        expectThrows("jcs_reject_double_value") { HiveJcs.dumps(mapOf("t" to 36.5)) }
        expectThrows("jcs_reject_big_long") { HiveJcs.dumps(mapOf("n" to 9_007_199_254_740_992L)) }
        expectThrows("jcs_reject_unpaired_surrogate_value") { HiveJcs.dumps("\uD800") }
    }

    private fun testCryptoAndCert() {
        val nodeId = "6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01"
        val fixedNow = 1_797_400_000_000L
        val km = makeKey(nodeId, fixedNow)
        check("uuid4_lower_only", HiveCrypto.validateUuid4(nodeId) && !HiveCrypto.validateUuid4(nodeId.uppercase()))
        check("hex32", HiveCrypto.isHex32("9b7e5d3c1a2f4e6d8c0b2a4f6e8d0c2b") && !HiveCrypto.isHex32("xyz"))
        check("nonce32", HiveCrypto.isNonce("00112233445566778899aabbccddeeff"))
        check("pair_code6", HiveCrypto.isPairCode6("012345") && !HiveCrypto.isPairCode6("12345"))
        checkEq("display_fp", "FAA4-70E0-1A46-B2D8", HiveCrypto.displayFingerprint(HiveVectors.TEST_PUB_FP))
        checkEq("short_node_id", "9f01", HiveCrypto.shortNodeId(nodeId))
        checkEq("b64_roundtrip", "abc", String(HiveCrypto.b64d("YWJj"), Charsets.UTF_8))
        expectThrows("b64_reject_whitespace") { HiveCrypto.b64d("YW Jj") }
        expectThrows("parse_pub_other_curve_or_garbage") { HiveCrypto.parsePublicKey(byteArrayOf(1, 2, 3)) }
        expectThrows("parse_pub_consistency_mismatch") {
            HiveCrypto.verifyKeyFingerprintConsistency(b64s(b64(HiveVectors.TEST_PUB_DER_B64)), HiveVectors.SAS_B_FP)
        }

        // X.509 v3：解析、验签、CN、BasicConstraints/KeyUsage/EKU、20 年、SPKI 指纹自洽
        val certDer = HiveCrypto.buildSelfSignedCertificateDer(
            km.pair.private, km.pair.public.encoded, HiveCrypto.defaultCertSpec(nodeId, fixedNow)
        )
        val cert = HiveCrypto.certFromDer(certDer)
        check("cert_der_roundtrip", cert.encoded.contentEquals(certDer))
        checkEq("cert_cn_node_id", "CN=$nodeId", cert.subjectX500Principal.name)
        cert.verify(km.pair.public)
        check("cert_verify_pub", true)
        checkEq("cert_basic_constraints_ca_false", -1, cert.basicConstraints)
        val ku = cert.keyUsage
        check("cert_key_usage_digital_signature", ku != null && ku.isNotEmpty() && ku[0])
        val eku = cert.extendedKeyUsage
        check("cert_eku_server_auth", eku != null && eku.contains("1.3.6.1.5.5.7.3.1"))
        check("cert_eku_client_auth", eku != null && eku.contains("1.3.6.1.5.5.7.3.2"))
        val spanDays = (cert.notAfter.time - cert.notBefore.time) / (24L * 3600L * 1000L)
        check("cert_validity_about_20_years", spanDays in (365L * 20 - 2)..(365L * 20 + 2), "days=$spanDays")
        check("cert_valid_now_window", cert.notBefore.time <= fixedNow && fixedNow <= cert.notAfter.time)
        checkEq("cert_spki_fingerprint", km.fp, HiveCrypto.fingerprintFromCertDer(certDer))
        val pem = HiveCrypto.certPemFromDer(certDer)
        check("cert_pem_parse_roundtrip", HiveCrypto.certDerFromPem(pem).contentEquals(certDer))

        // ECDSA 签名/验签
        val data = "hello-hive".toByteArray(Charsets.UTF_8)
        val sig = HiveCrypto.signBytes(km.priv, data)
        check("ecdsa_verify", HiveCrypto.verifyBytes(km.pair.public, sig, data))
        check("ecdsa_verify_wrong_data_rejected", !HiveCrypto.verifyBytes(km.pair.public, sig, "hello-hive!".toByteArray()))
        val ctx = HivePairContext.build("hive/0.1", HiveVectors.SAS_PAIR_ID, HiveVectors.SAS_A_NODE_ID, HiveVectors.SAS_B_NODE_ID, HiveVectors.SAS_A_FP, HiveVectors.SAS_B_FP, HiveVectors.SAS_NONCE_A, HiveVectors.SAS_NONCE_B)
        check("sas_format_4_4", HiveCrypto.computeSas(ctx).matches(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$")))
    }
    private fun testCaps() {
        val dir = tempDir("hive-caps")
        try {
            val base = HiveCapsInputs(
                cameraPermission = true,
                recordAudioPermission = true,
                cameraHardware = true,
                microphoneHardware = true,
                yoloModelPresent = true,
                faceDetectModelPresent = true,
                faceRecognizeModelPresent = true,
                voiceModelPresent = true,
                notificationsEnabled = true
            )
            val r1 = HiveCaps.resolveAndPersist(dir, base)
            checkEq("caps_first_revision_1", 1, r1.revision)
            check("caps_changed_first", r1.changed)
            check("caps_digest_valid", HiveCaps.verifyCapsDigest(r1.caps))
            check("caps_no_float", !HiveCaps.containsFloatingPoint(r1.caps))
            val services = HiveJson.asMap(r1.caps["services"]) ?: emptyMap()
            checkEq("caps_sys_battery_available", "available", (HiveJson.asMap(services["sys.battery"]) ?: emptyMap())["state"])
            checkEq("caps_ui_display_available", "available", (HiveJson.asMap(services["ui.display"]) ?: emptyMap())["state"])
            check("caps_dynamic_values_absent", !HiveJson.stringify(r1.caps).contains("temperature") &&
                !HiveJson.stringify(r1.caps).contains("battery_level"))
            check("caps_state_file_written", File(dir, HiveCaps.CAPS_STATE_FILE).isFile)
            val stateObj = HiveJson.asMap(HiveJson.parse(File(dir, HiveCaps.CAPS_STATE_FILE).readText()))
            checkEq("caps_state_revision", 1L, HiveJson.asLong(stateObj?.get("caps_revision")))
            checkEq("caps_state_digest", r1.digest, stateObj?.get("caps_digest"))

            val r2 = HiveCaps.resolveAndPersist(dir, base)
            checkEq("caps_same_content_revision_stays_1", 1, r2.revision)
            check("caps_same_content_not_changed", !r2.changed)

            val changedInputs = base.copy(cameraPermission = false)
            val r3 = HiveCaps.resolveAndPersist(dir, changedInputs)
            checkEq("caps_changed_content_revision_plus_1", 2, r3.revision)
            check("caps_changed_content_flag", r3.changed)
            val cam = HiveJson.asMap(HiveJson.asMap(r3.caps["services"])?.get("vision.camera")) ?: emptyMap()
            checkEq("caps_camera_unavailable_state", "unavailable", cam["state"])
            check("caps_camera_reason_present", (cam["reason"] as? String)?.isNotBlank() == true)

            val r4 = HiveCaps.resolveAndPersist(dir, changedInputs)
            checkEq("caps_restart_keeps_revision_2", 2, r4.revision)

            val tampered = HiveJson.deepCopyMap(r1.caps)
            val svc = HiveJson.asMap(tampered["services"])?.let { LinkedHashMap(it) }
            if (svc != null) {
                svc["vision.camera"] = linkedMapOf("state" to "available", "tampered" to true)
                tampered["services"] = svc
            }
            check("caps_digest_detects_tamper", !HiveCaps.verifyCapsDigest(tampered))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testStatus() {
        val now = 1_797_400_100_000L
        val base = HiveStatusInput(
            engineStartedAtMs = now - 20_000L,
            nowMs = now,
            cameraState = "available",
            micState = "available",
            batteryLevel = 87,
            batteryCharging = true,
            temperatureC = 36.5,
            storageFreeBytes = 51_234_567_890L,
            busy = false
        )
        val rollback = HiveStatus.compute(base.copy(counterRollbackHalted = true, powerGuardPaused = true, powerGuardPauseReason = "电量低于 20%"))
        checkEq("status_priority_rollback", "maintenance", rollback.nodeStatus)
        checkEq("status_priority_rollback_reason", "counter_rollback", rollback.pauseReason)

        val paused = HiveStatus.compute(base.copy(powerGuardPaused = true, powerGuardPauseReason = "电量低于 20%"))
        checkEq("status_priority_powerguard", "maintenance", paused.nodeStatus)
        checkEq("status_priority_powerguard_reason", "电量低于 20%", paused.pauseReason)

        val starting = HiveStatus.compute(base.copy(engineStartedAtMs = now - 5_000L, cameraState = "unavailable", powerGuardPaused = false))
        checkEq("status_priority_restarting", "restarting", starting.nodeStatus)

        val degraded = HiveStatus.compute(base.copy(cameraState = "unavailable"))
        checkEq("status_degraded_camera", "degraded", degraded.nodeStatus)
        val degradedMic = HiveStatus.compute(base.copy(micState = "unavailable"))
        checkEq("status_degraded_mic", "degraded", degradedMic.nodeStatus)
        val ready = HiveStatus.compute(base)
        checkEq("status_ready", "ready", ready.nodeStatus)

        val obj = HiveStatus.buildStatusObject(paused, base.copy(powerGuardPaused = true), since = 12345L)
        checkEq("status_obj_node_status", "maintenance", obj["node_status"])
        checkEq("status_obj_since", 12345L, obj["since"])
        checkEq("status_obj_busy", false, obj["busy"])
        checkEq("status_obj_pause_reason", "电量低于 20%", obj["pause_reason"])
        checkEq("status_obj_temp_double", 36.5, obj["temperature_c"])
        val bat = HiveJson.asMap(obj["battery"]) ?: emptyMap()
        checkEq("status_obj_battery_level", 87, bat["level"])
        checkEq("status_obj_battery_charging", true, bat["charging"])
        checkEq("status_obj_battery_pause_reason", "电量低于 20%", bat["pause_reason"])
        // 允许浮点：能被 HiveJson 序列化为合法 JSON
        val jsonText = HiveJson.stringify(obj)
        check("status_obj_json_temp_double", jsonText.contains("36.5") && HiveJson.parse(jsonText) is Map<*, *>)
    }

    private fun testProtocol() {
        checkEq("error_status_count", 9, HiveProtocol.ERROR_STATUS.size)
        checkEq("error_status_400", 400, HiveProtocol.ERROR_STATUS["bad_request"])
        checkEq("error_status_401", 401, HiveProtocol.ERROR_STATUS["unauthorized"])
        checkEq("error_status_403", 403, HiveProtocol.ERROR_STATUS["forbidden"])
        checkEq("error_status_404", 404, HiveProtocol.ERROR_STATUS["not_found"])
        checkEq("error_status_409", 409, HiveProtocol.ERROR_STATUS["conflict"])
        checkEq("error_status_410", 410, HiveProtocol.ERROR_STATUS["expired"])
        checkEq("error_status_429", 429, HiveProtocol.ERROR_STATUS["rate_limited"])
        checkEq("error_status_500", 500, HiveProtocol.ERROR_STATUS["internal"])
        checkEq("error_status_503", 503, HiveProtocol.ERROR_STATUS["unavailable"])
        val env = HiveProtocol.envelope(mapOf("a" to 1L))
        checkEq("envelope_proto", "hive/0.1", env["proto"])
        check("envelope_has_message_id", HiveCrypto.validateUuid4(env["message_id"]))
        check("envelope_has_created_at", HiveJson.asLong(env["created_at"]) != null)
        check("envelope_has_body", HiveJson.asMap(env["body"]) != null)
        val err = HiveProtocol.errorEnvelope("forbidden", "x")
        check("error_envelope_no_body", !err.containsKey("body"))
        val errObj = HiveJson.asMap(err["error"]) ?: emptyMap()
        checkEq("error_envelope_code", "forbidden", errObj["code"])
        checkEq("error_envelope_retryable", false, errObj["retryable"])

        val unwrapped = HiveProtocol.unwrapEnvelope(env)
        checkEq("unwrap_body_a", 1L, unwrapped.body["a"])
        check("unwrap_message_id", unwrapped.messageId != null)
        checkEq("unwrap_raw_body", 2L, HiveProtocol.unwrapEnvelope(mapOf("b" to 2L)).body["b"])
        expectHiveError("unwrap_wrong_proto_400", 400) {
            HiveProtocol.unwrapEnvelope(mapOf("proto" to "hive/9", "body" to mapOf("a" to 1L)))
        }
        expectHiveError("parse_body_invalid_400", 400) { HiveProtocol.parseBodyBytes("{bad".toByteArray()) }
        check("parse_body_empty_map", HiveProtocol.parseBodyBytes(ByteArray(0)).isEmpty())
        check("reserved_main_paths", !HiveProtocol.isReservedMainPath("/hive/v0/ops") &&
            HiveProtocol.isReservedMainPath("/hive/v0/key/rotate") &&
            HiveProtocol.isReservedMainPath("/hive/v0/pair/begin"))
        check("pair_paths", HiveProtocol.isPairPath("/hive/v0/pair/begin") &&
            HiveProtocol.isPairPath("/hive/v0/pair/accept") &&
            HiveProtocol.isPairPath("/hive/v0/pair/cancel") &&
            !HiveProtocol.isPairPath("/hive/v0/pair/other"))
        checkEq("path_only_query", "/hive/v0/whoami", HiveProtocol.pathOnly("/hive/v0/whoami?x=1"))
        checkEq("timeout_normal_5s", 5_000L, HiveProtocol.NORMAL_TIMEOUT_MS)
        checkEq("timeout_table_sync_10s", 10_000L, HiveProtocol.TABLE_SYNC_TIMEOUT_MS)
        checkEq("timeout_pair_begin_accept_10s", 10_000L, HiveProtocol.PAIR_BEGIN_ACCEPT_TIMEOUT_MS)
        checkEq("timeout_pair_cancel_5s", 5_000L, HiveProtocol.PAIR_CANCEL_TIMEOUT_MS)
    }
    private fun testCounterAndStore() {
        val dir = tempDir("hive-store")
        try {
            // 原子写覆盖
            val f = File(dir, "a/b/atomic.txt")
            HiveStore.atomicWriteBytes(f, "one".toByteArray())
            checkEq("atomic_write_first", "one", f.readText())
            HiveStore.atomicWriteBytes(f, "two".toByteArray())
            checkEq("atomic_write_overwrite", "two", f.readText())
            checkEq("atomic_no_tmp_left", 0, File(dir, "a/b").listFiles()?.count { it.name.endsWith(".tmp") } ?: 0)

            // CounterStore：递增、先落盘、重启不归零、备份恢复、损坏拒绝归零
            val cDir = File(dir, "counter")
            val c1 = CounterStore(cDir, "node-1")
            checkEq("counter_initial_0", 0L, c1.current)
            checkEq("counter_next_1", 1L, c1.next())
            checkEq("counter_next_2", 2L, c1.next())
            check("counter_main_written", File(cDir, "counter.json").isFile)
            check("counter_bak_written", File(cDir, "counter.json.bak").isFile)
            val mainObj = HiveJson.asMap(HiveJson.parse(File(cDir, "counter.json").readText()))
            checkEq("counter_main_value", 2L, HiveJson.asLong(mainObj?.get("counter")))
            val c2 = CounterStore(cDir, "node-1")
            checkEq("counter_restart_not_zero", 2L, c2.current)
            checkEq("counter_restart_next_3", 3L, c2.next())

            // 主文件损坏但备份有效 → 取备份最大值
            File(cDir, "counter.json").writeText("{broken")
            val c3 = CounterStore(cDir, "node-1")
            checkEq("counter_recover_from_bak", 3L, c3.current)

            // 主/备都损坏 → 拒绝归零
            File(cDir, "counter.json").writeText("{broken")
            File(cDir, "counter.json.bak").writeText("not-json")
            expectThrows("counter_corrupt_refuses_zero") { CounterStore(cDir, "node-1") }

            // TrustStore：原子写、重启加载、hints、撤销、API 列表
            val tDir = File(dir, "trust-root")
            val ts = TrustStore(tDir)
            val km = makeKey("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01")
            val rec = ts.upsertTrusted(
                linkedMapOf(
                    "peer_node_id" to "6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01",
                    "peer_identity_public_key" to km.pubB64,
                    "key_fingerprint" to km.fp,
                    "key_version" to 1,
                    "paired_at" to 1_797_400_000_000L,
                    "peer_name" to "客厅电脑",
                    "peer_certificate_pem" to km.certPem,
                    "peer_address" to "192.168.27.123",
                    "peer_port" to 8940
                )
            )
            checkEq("trust_record_status", "trusted", rec["trust_status"])
            check("trust_allowed_ops_empty", (rec["allowed_ops"] as? List<*>)?.isEmpty() == true)
            check("trust_revoked_at_null", rec.containsKey("revoked_at") && rec["revoked_at"] == null)
            check("trust_file_without_private_key", !File(tDir, "trust/${km.let { "6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01" }}.json").readText().contains("PRIVATE KEY"))
            val ts2 = TrustStore(tDir)
            check("trust_reload_find_fp", ts2.findTrustedByFingerprint(km.fp) != null)
            check("trust_reload_cert_pems", ts2.trustedCertPems().size == 1)
            ts2.updateHints("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01", address = "192.168.27.200", port = 8950)
            val ts3 = TrustStore(tDir)
            checkEq("trust_hints_persist_address", "192.168.27.200", ts3.get("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01")?.get("peer_address"))
            checkEq("trust_hints_persist_port", 8950L, HiveJson.asLong(ts3.get("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01")?.get("peer_port")))
            ts3.markRevoked("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01", "user_revoke", 1_797_400_100_000L)
            val ts4 = TrustStore(tDir)
            checkEq("trust_revoked_persist", "revoked", ts4.get("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01")?.get("trust_status"))
            check("trust_revoked_not_trusted", !ts4.isTrusted("6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01"))
            check("trust_trusted_certs_empty_after_revoke", ts4.trustedCertPems().isEmpty())
            val api = ts4.toApiList()
            checkEq("trust_api_list_size", 1, api.size)
            checkEq("trust_api_list_status", "revoked", api[0]["trust_status"])

            // AuditLog：隐私字段过滤 + JSONL
            val aDir = File(dir, "audit")
            val audit = AuditLog(aDir)
            audit.write("pair_trusted", linkedMapOf(
                "peer_node_id" to "abc",
                "peer_name" to "客厅电脑",
                "code" to "123456",
                "pair_code" to "654321",
                "private_key" to "SECRET-KEY",
                "token" to "tok-xyz",
                "sig_a" to "MEYCIQ"
            ))
            audit.write("identity_reset", linkedMapOf("node_short" to "9f01"))
            val lines = File(aDir, "audit.jsonl").readLines()
            checkEq("audit_two_lines", 2, lines.size)
            val all = lines.joinToString("\n")
            check("audit_not_contains_code", !all.contains("123456") && !all.contains("654321"))
            check("audit_not_contains_secret", !all.contains("SECRET-KEY") && !all.contains("tok-xyz") && !all.contains("MEYCIQ"))
            check("audit_contains_event", all.contains("pair_trusted") && all.contains("identity_reset"))
            val resetObj = HiveJson.asMap(HiveJson.parse(lines[1])) ?: emptyMap()
            checkEq("audit_reset_short_code", "9f01", resetObj["node_short"])
            check("audit_reset_has_ts", HiveJson.asLong(resetObj["ts"]) != null)

            // PortStore
            checkEq("port_none_initially", null, HivePortStore.read(dir))
            HivePortStore.write(dir, 8953)
            checkEq("port_roundtrip", 8953, HivePortStore.read(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
    private fun testStatementsAndTable() {
        val dir = tempDir("hive-table")
        try {
            val now = 1_797_400_100_000L
            val aId = "11111111-1111-4111-8111-111111111111"
            val bId = "22222222-2222-4222-8222-222222222222"
            val cId = "33333333-3333-4333-8333-333333333333"
            val dId = "44444444-4444-4444-8444-444444444444"
            val a = makeKey(aId)
            val b = makeKey(bId)
            val c = makeKey(cId)
            val d = makeKey(dId)
            val caps = HiveCaps.build(HiveCapsInputs(cameraPermission = true, recordAudioPermission = true, cameraHardware = true, microphoneHardware = true), 1)

            val trust = TrustStore(File(dir, "trust-root"))
            fun addTrust(km: KeyMaterial, id: String, name: String) {
                trust.upsertTrusted(linkedMapOf(
                    "peer_node_id" to id,
                    "peer_identity_public_key" to km.pubB64,
                    "key_fingerprint" to km.fp,
                    "key_version" to 1,
                    "paired_at" to now - 1000,
                    "peer_name" to name,
                    "peer_certificate_pem" to km.certPem,
                    "peer_address" to "192.168.27.123",
                    "peer_port" to 8940
                ))
            }
            addTrust(b, bId, "客厅电脑")
            addTrust(d, dId, "书房电脑")

            fun stmt(km: KeyMaterial, origin: String, counter: Long, name: String = "客厅电脑",
                     status: String = "ready", issued: Long = now - 1000, expires: Long = now + 299_000): LinkedHashMap<String, Any?> =
                HiveStatements.signStatement(
                    km.priv, km.pubB64, km.fp, origin, "9b7e5d3c1a2f4e6d8c0b2a4f6e8d0c2b",
                    counter, name, status, 1, caps, issued, expires
                )

            fun env(st: Map<String, Any?>, relayedBy: String, hops: Int, observedAt: Long = now, source: String = relayedBy): LinkedHashMap<String, Any?> =
                linkedMapOf(
                    "statement" to HiveJson.deepCopy(st),
                    "relayed_by" to relayedBy,
                    "hops" to hops.toLong(),
                    "observed_at" to observedAt,
                    "source_node_id" to source
                )

            val table = HiveNodeTable(aId, trust, nowFn = { now })

            val sB1 = stmt(b, bId, 1)
            val r1 = table.mergeEnvelope(env(sB1, bId, 0), bId, now)
            checkEq("table_accept_direct", "accepted", r1.status)
            val row = r1.row ?: error("no row")
            checkEq("table_row_signature_valid", true, row["signature_valid"])
            checkEq("table_row_identity_verified", true, row["identity_verified"])
            checkEq("table_row_trust_status", "trusted", row["trust_status"])
            checkEq("table_row_link_status", "up", row["link_status"])
            checkEq("table_row_session_status", "active", row["session_status"])
            checkEq("table_row_node_status", "ready", row["node_status"])
            checkEq("table_row_accepted_counter", 1L, row["accepted_counter"])
            checkEq("table_row_local_expiry", now + 300_000L, row["local_expiry"])
            val src = HiveJson.asMap(row["source"]) ?: emptyMap()
            checkEq("table_row_source_direct", "direct", src["kind"])
            checkEq("table_row_source_hops_0", 0L, src["hops"])

            // 重复 / 旧 counter
            checkEq("table_duplicate", "duplicate", table.mergeEnvelope(env(sB1, bId, 0), bId, now).status)
            val sB0 = stmt(b, bId, 0)
            checkEq("table_old_counter", "old_counter", table.mergeEnvelope(env(sB0, bId, 0), bId, now).status)

            // 同 counter 异内容 → conflict，不选边、不覆盖
            val sB1Diff = stmt(b, bId, 1, name = "改名的电脑")
            checkEq("table_conflict", "conflict", table.mergeEnvelope(env(sB1Diff, bId, 0), bId, now).status)
            val conflictRow = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("table_conflict_flag", true, conflictRow?.get("conflict"))
            checkEq("table_conflict_keeps_old_name", "客厅电脑", conflictRow?.get("name"))
            checkEq("table_conflict_keeps_counter", 1L, conflictRow?.get("accepted_counter"))

            // 更大 counter 正常接受并清除 conflict
            val sB2 = stmt(b, bId, 2, name = "客厅电脑2")
            val r2 = table.mergeEnvelope(env(sB2, bId, 0), bId, now)
            checkEq("table_newer_counter_accepted", "accepted", r2.status)
            checkEq("table_conflict_cleared", false, r2.row?.get("conflict"))
            checkEq("table_name_updated", "客厅电脑2", r2.row?.get("name"))

            // 过期声明丢弃
            val expired = stmt(b, bId, 3, issued = now - 700_000, expires = now - 400_000)
            checkEq("table_expired_rejected", "expired", table.mergeEnvelope(env(expired, bId, 0), bId, now).status)

            // 篡改声明丢弃
            val tampered = stmt(b, bId, 4)
            tampered["name"] = "被篡改"
            checkEq("table_tampered_rejected", "invalid_signature", table.mergeEnvelope(env(tampered, bId, 0), bId, now).status)

            // key_fingerprint 与公钥不自洽 → 丢弃
            val badFp = stmt(b, bId, 5)
            badFp["key_fingerprint"] = c.fp
            checkEq("table_fingerprint_mismatch", "fingerprint_mismatch", table.mergeEnvelope(env(badFp, bId, 0), bId, now).status)

            // 信任记录公钥与声明公钥不一致 → identity_mismatch（即便自带签名有效）
            val wrongKey = stmt(c, bId, 6)
            checkEq("table_identity_mismatch", "identity_mismatch", table.mergeEnvelope(env(wrongKey, bId, 0), bId, now).status)

            // 未知节点：只 signature_valid=true，其余 false/unknown；TTL 截到 300000
            val sC = stmt(c, cId, 1, name = "未知设备", issued = now - 10_000, expires = now + 590_000)
            val rc = table.mergeEnvelope(env(sC, bId, 0), bId, now)
            checkEq("table_unknown_node_accepted", "accepted", rc.status)
            checkEq("table_unknown_sig_valid", true, rc.row?.get("signature_valid"))
            checkEq("table_unknown_identity_verified", false, rc.row?.get("identity_verified"))
            checkEq("table_unknown_trust_status", "unknown", rc.row?.get("trust_status"))
            checkEq("table_unknown_ttl_cap_300000", now + 300_000L, rc.row?.get("local_expiry"))
            val cSrc = HiveJson.asMap(rc.row?.get("source")) ?: emptyMap()
            checkEq("table_relayed_source_kind", "relayed", cSrc["kind"])
            checkEq("table_relayed_hops_1", 1L, cSrc["hops"])
            checkEq("table_relayed_link_unknown", "unknown", rc.row?.get("link_status"))
            checkEq("table_relayed_session_none", "none", rc.row?.get("session_status"))

            // hops>2 必须丢弃；hops=2 接收但不转发
            checkEq("table_hops_3_discard", "hops_exceeded", table.mergeEnvelope(env(sC, bId, 3), bId, now).status)
            val sD = stmt(d, dId, 1, name = "书房电脑")
            val rd2 = table.mergeEnvelope(env(sD, dId, 2), dId, now)
            checkEq("table_hops_2_accepted_as_relayed", "accepted", rd2.status)
            checkEq("table_hops_2_source_hops", 2L, HiveJson.asMap(rd2.row?.get("source"))?.get("hops"))

            // 自己声明忽略
            val sA = stmt(a, aId, 1, name = "本机")
            checkEq("table_self_statement", "self_statement", table.mergeEnvelope(env(sA, aId, 0), aId, now).status)

            // seenMap 包含自己与已接受 counter
            val seen = table.seenMap(9L)
            checkEq("table_seen_self", 9L, seen[aId])
            checkEq("table_seen_b", 2L, seen[bId])
            checkEq("table_seen_c", 1L, seen[cId])
            checkEq("table_seen_d", 1L, seen[dId])

            // TTL 过期 → node_status unknown / statement_fresh false
            val rowsLater = table.effectiveRows(now + 300_001L)
            val bLater = rowsLater.firstOrNull { it["node_id"] == bId }
            checkEq("table_ttl_expired_node_status_unknown", "unknown", bLater?.get("node_status"))
            checkEq("table_ttl_expired_fresh_false", false, bLater?.get("statement_fresh"))

            // 链路：90s suspect，180s down，收到已认证流量 → up，bye → down
            val table2 = HiveNodeTable(aId, trust, nowFn = { now })
            table2.mergeEnvelope(env(stmt(d, dId, 1, name = "书房电脑"), dId, 0), dId, now)
            table2.ensurePeerPlaceholder(bId, now)
            table2.effectiveRows(now + 91_000L).firstOrNull { it["node_id"] == dId }?.let {
                checkEq("link_90s_suspect", "suspect", it["link_status"])
            } ?: check("link_90s_row", false)
            table2.effectiveRows(now + 181_000L).firstOrNull { it["node_id"] == dId }?.let {
                checkEq("link_180s_down", "down", it["link_status"])
                checkEq("link_180s_session_closed", "closed", it["session_status"])
            } ?: check("link_180s_row", false)
            table2.recordPeerTraffic(dId, now + 200_000L, "192.168.27.123", 8940)
            table2.effectiveRows(now + 200_000L).firstOrNull { it["node_id"] == dId }?.let {
                checkEq("link_traffic_up", "up", it["link_status"])
                checkEq("link_traffic_active", "active", it["session_status"])
            }
            table2.recordLinkDown(dId, now + 200_001L)
            table2.effectiveRows(now + 200_001L).firstOrNull { it["node_id"] == dId }?.let {
                checkEq("link_bye_down", "down", it["link_status"])
            }

            // outgoingForPeer：不回发来源、hops 封顶、只发比 since 新的行
            val table3 = HiveNodeTable(aId, trust, nowFn = { now })
            table3.mergeEnvelope(env(stmt(d, dId, 1, name = "书房电脑"), dId, 0), dId, now)      // direct
            val cRelayed = table3.mergeEnvelope(env(sC, dId, 1), dId, now)                         // relayed from D
            checkEq("relay_c_from_d", "accepted", cRelayed.status)
            val ownA = stmt(a, aId, 7, name = "本机")
            val out = table3.outgoingForPeer(bId, emptyMap(), ownA, now)
            val ownEnv = out.firstOrNull { (it["statement"] as? Map<*, *>)?.get("origin_node_id") == aId }
            check("outgoing_includes_own", ownEnv != null)
            checkEq("outgoing_own_hops_0", 0L, ownEnv?.get("hops"))
            checkEq("outgoing_own_relayed_by_self", aId, ownEnv?.get("relayed_by"))
            checkEq("outgoing_own_source_self", aId, ownEnv?.get("source_node_id"))
            val dEnv = out.firstOrNull { (it["statement"] as? Map<*, *>)?.get("origin_node_id") == dId }
            check("outgoing_includes_d", dEnv != null)
            checkEq("outgoing_d_hops_1", 1L, dEnv?.get("hops"))
            val cEnv = out.firstOrNull { (it["statement"] as? Map<*, *>)?.get("origin_node_id") == cId }
            check("outgoing_relay_c_hops_2", cEnv != null && cEnv["hops"] == 2L)
            // 不回发给来源 D：C 是 D 告诉我的，outgoingForPeer(D) 不应包含 C
            val outD = table3.outgoingForPeer(dId, emptyMap(), ownA, now)
            check("outgoing_no_back_to_source", outD.none { (it["statement"] as? Map<*, *>)?.get("origin_node_id") == cId })
            // since 过滤掉旧行
            val outSince = table3.outgoingForPeer(bId, mapOf(aId to 7L, dId to 1L, cId to 1L), ownA, now)
            check("outgoing_since_filters", outSince.isEmpty())

            // 同 counter 采用 JCS 规范化比较（对象键顺序不影响 duplicate）
            val table4 = HiveNodeTable(aId, trust, nowFn = { now })
            val sB1Reordered = LinkedHashMap<String, Any?>()
            val keys = sB1.keys.toList().reversed()
            for (k in keys) sB1Reordered[k] = sB1[k]
            table4.mergeEnvelope(env(sB1, bId, 0), bId, now)
            checkEq("table_duplicate_reordered_keys", "duplicate", table4.mergeEnvelope(env(sB1Reordered, bId, 0), bId, now).status)
        } finally {
            dir.deleteRecursively()
        }
    }
    private fun testNodePersistence() {
        val dir = tempDir("hive-nodes")
        try {
            val now = 1_797_400_200_000L
            val aId = "11111111-1111-4111-8111-111111111111"
            val bId = "22222222-2222-4222-8222-222222222222"
            val cId = "33333333-3333-4333-8333-333333333333"
            val b = makeKey(bId)
            val c = makeKey(cId)
            val caps = HiveCaps.build(
                HiveCapsInputs(cameraPermission = true, recordAudioPermission = true, cameraHardware = true, microphoneHardware = true),
                1
            )
            val trust = TrustStore(File(dir, "trust-root"))
            trust.upsertTrusted(
                linkedMapOf(
                    "peer_node_id" to bId,
                    "peer_identity_public_key" to b.pubB64,
                    "key_fingerprint" to b.fp,
                    "key_version" to 1,
                    "paired_at" to now - 1000,
                    "peer_name" to "客厅电脑",
                    "peer_certificate_pem" to b.certPem,
                    "peer_address" to "192.168.27.123",
                    "peer_port" to 8940
                )
            )
            fun stmt(km: KeyMaterial, origin: String, counter: Long, name: String): LinkedHashMap<String, Any?> =
                HiveStatements.signStatement(
                    km.priv, km.pubB64, km.fp, origin, "9b7e5d3c1a2f4e6d8c0b2a4f6e8d0c2b",
                    counter, name, "ready", 1, caps, now - 1000, now + 299_000
                )
            fun env(st: Map<String, Any?>, relayedBy: String, hops: Int): LinkedHashMap<String, Any?> =
                linkedMapOf(
                    "statement" to HiveJson.deepCopy(st),
                    "relayed_by" to relayedBy,
                    "hops" to hops.toLong(),
                    "observed_at" to now,
                    "source_node_id" to relayedBy
                )

            val dataDir = File(dir, "hive-data")
            dataDir.mkdirs()
            val table = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = dataDir)
            val sB1 = stmt(b, bId, 1, "客厅电脑")
            checkEq("nodes_persist_accept_b", "accepted", table.mergeEnvelope(env(sB1, bId, 0), bId, now).status)
            val sB1Diff = stmt(b, bId, 1, "改名的电脑")
            checkEq("nodes_persist_conflict", "conflict", table.mergeEnvelope(env(sB1Diff, bId, 0), bId, now).status)
            val sC1 = stmt(c, cId, 1, "书房电脑")
            checkEq("nodes_persist_accept_c_relayed", "accepted", table.mergeEnvelope(env(sC1, bId, 1), bId, now).status)

            val nodesFile = File(dataDir, HiveStore.NODES_FILE)
            check("nodes_file_written", nodesFile.isFile)
            val nodesText = nodesFile.readText(Charsets.UTF_8)
            check("nodes_file_has_nodes", nodesText.contains("\"nodes\""))
            check("nodes_file_no_private_key", !nodesText.contains("PRIVATE KEY"))

            // 读路径不写盘
            nodesFile.setLastModified(now - 86_400_000L)
            val beforeMtime = nodesFile.lastModified()
            table.effectiveRows(now + 1_000L)
            table.seenMap()
            table.outgoingForPeer(aId, emptyMap(), null, now + 1_000L)
            checkEq("nodes_read_path_no_write", beforeMtime, nodesFile.lastModified())

            // 写盘 → 重建：字段保留，链路/会话/计时重置
            val restoredNow = now + 1_000L
            val restored = HiveNodeTable(aId, trust, nowFn = { restoredNow }, dataDir = dataDir)
            checkEq("nodes_restore_size", 2, restored.size())
            val rows = restored.allRows()
            val bRow = rows.firstOrNull { it["node_id"] == bId }
            val cRow = rows.firstOrNull { it["node_id"] == cId }
            check("nodes_restore_b_present", bRow != null)
            check("nodes_restore_c_present", cRow != null)
            checkEq("nodes_restore_name", "客厅电脑", bRow?.get("name"))
            checkEq("nodes_restore_counter", 1L, bRow?.get("accepted_counter"))
            checkEq("nodes_restore_conflict", true, bRow?.get("conflict"))
            checkEq("nodes_restore_observed_at", now, bRow?.get("observed_at"))
            checkEq("nodes_restore_local_expiry", now + 300_000L, bRow?.get("local_expiry"))
            check("nodes_restore_statement", bRow?.get("statement") is Map<*, *>)
            checkEq("nodes_restore_source_direct", "direct", HiveJson.asMap(bRow?.get("source"))?.get("kind"))
            checkEq("nodes_restore_caps_revision", 1, bRow?.get("caps_revision"))
            checkEq("nodes_restore_caps_digest", caps["caps_digest"], bRow?.get("caps_digest"))
            checkEq("nodes_restore_last_hops", 0L, bRow?.get("last_statement_hops"))

            checkEq("nodes_restore_b_link_unknown", "unknown", bRow?.get("link_status"))
            checkEq("nodes_restore_b_session_none", "none", bRow?.get("session_status"))
            checkEq("nodes_restore_b_link_down_false", false, bRow?.get("link_down"))
            checkEq("nodes_restore_b_last_auth_zero", 0L, bRow?.get("last_auth_ms"))
            checkEq("nodes_restore_b_last_seen_zero", 0L, bRow?.get("last_seen_at"))

            // 恢复后 1 秒内不得“又算成 up”
            val effNow = restored.effectiveRows(restoredNow)
            val bEff = effNow.firstOrNull { it["node_id"] == bId }
            checkEq("nodes_restore_effective_link_unknown", "unknown", bEff?.get("link_status"))
            checkEq("nodes_restore_effective_session_none", "none", bEff?.get("session_status"))
            checkEq("nodes_restore_effective_status_ready", "ready", bEff?.get("node_status"))

            // relayed 行恢复与中继掉线
            checkEq("nodes_restore_relayed_source", "relayed", HiveJson.asMap(cRow?.get("source"))?.get("kind"))
            checkEq("nodes_restore_relayed_hops", 1L, HiveJson.asMap(cRow?.get("source"))?.get("hops"))
            checkEq("nodes_restore_relayed_last_hops", 1L, cRow?.get("last_statement_hops"))
            restored.recordPeerTraffic(bId, restoredNow + 2_000L)
            checkEq(
                "nodes_restore_traffic_link_up",
                "up",
                restored.effectiveRows(restoredNow + 2_000L).firstOrNull { it["node_id"] == bId }?.get("link_status")
            )
            restored.recordLinkDown(bId, restoredNow + 3_000L)
            val afterDown = restored.effectiveRows(restoredNow + 3_000L)
            checkEq("nodes_restore_relay_linkdown_b_down", "down", afterDown.firstOrNull { it["node_id"] == bId }?.get("link_status"))
            checkEq("nodes_restore_relay_node_unknown", "unknown", afterDown.firstOrNull { it["node_id"] == cId }?.get("node_status"))

            // 中继恢复重算：邻居流量回 up（非 up → up，且声明 TTL 未过）→ 经它的 relayed 行回 ready
            val relayBackNow = restoredNow + 4_000L
            restored.recordPeerTraffic(bId, relayBackNow)
            val cBack = restored.allRows().firstOrNull { it["node_id"] == cId }
            checkEq("nodes_relay_restore_c_ready", "ready", cBack?.get("node_status"))
            checkEq("nodes_relay_restore_c_link_unknown", "unknown", cBack?.get("link_status"))
            checkEq("nodes_relay_restore_c_session_none", "none", cBack?.get("session_status"))
            checkEq("nodes_relay_restore_c_counter_unchanged", 1L, cBack?.get("accepted_counter"))
            checkEq(
                "nodes_relay_restore_c_statement_counter_unchanged",
                1L,
                HiveJson.asLong(HiveJson.asMap(cBack?.get("statement"))?.get("counter"))
            )
            val backEff = restored.effectiveRows(relayBackNow)
            checkEq(
                "nodes_relay_restore_effective_c_ready",
                "ready",
                backEff.firstOrNull { it["node_id"] == cId }?.get("node_status")
            )

            // 中继恢复只救 TTL 内仍有效的声明：已过期声明即使邻居回 up 也不恢复
            val relayTtlDir = File(dir, "relay-ttl")
            relayTtlDir.mkdirs()
            val tRelay = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = relayTtlDir)
            val sCShort = HiveStatements.signStatement(
                c.priv, c.pubB64, c.fp, cId, "9b7e5d3c1a2f4e6d8c0b2a4f6e8d0c2b",
                1, "书房电脑", "ready", 1, caps, now - 1_000, now + 10_000
            )
            checkEq("relay_ttl_accept_b", "accepted", tRelay.mergeEnvelope(env(sB1, bId, 0), bId, now).status)
            checkEq("relay_ttl_accept_c", "accepted", tRelay.mergeEnvelope(env(sCShort, bId, 1), bId, now).status)
            tRelay.recordLinkDown(bId, now + 1_000L)
            checkEq(
                "relay_ttl_down_c_unknown",
                "unknown",
                tRelay.allRows().firstOrNull { it["node_id"] == cId }?.get("node_status")
            )
            tRelay.recordPeerTraffic(bId, now + 2_000L)
            checkEq(
                "relay_ttl_within_restored",
                "ready",
                tRelay.allRows().firstOrNull { it["node_id"] == cId }?.get("node_status")
            )
            tRelay.recordLinkDown(bId, now + 3_000L)
            tRelay.recordPeerTraffic(bId, now + 20_000L)
            checkEq(
                "relay_ttl_expired_not_restored",
                "unknown",
                tRelay.allRows().firstOrNull { it["node_id"] == cId }?.get("node_status")
            )

            // 落盘归一化：load 后盘上 link/session/计时已归一；无变化时不重写（mtime 不变）
            val normDir = File(dir, "nodes-normalize")
            normDir.mkdirs()
            val legacyRow = LinkedHashMap<String, Any?>()
            legacyRow["node_id"] = bId
            legacyRow["name"] = "客厅电脑"
            legacyRow["trust_status"] = "trusted"
            legacyRow["signature_valid"] = true
            legacyRow["identity_verified"] = true
            legacyRow["node_status"] = "ready"
            legacyRow["link_status"] = "up"
            legacyRow["session_status"] = "active"
            legacyRow["link_down"] = true
            legacyRow["last_auth_ms"] = 111L
            legacyRow["last_seen_at"] = 222L
            legacyRow["received_at"] = 333L
            legacyRow["source"] = linkedMapOf<String, Any?>("kind" to "direct", "hops" to 0L)
            legacyRow["accepted_counter"] = 1L
            HiveStore.saveNodes(normDir, listOf(legacyRow), now)
            val normFile = File(normDir, HiveStore.NODES_FILE)
            val normTable = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = normDir)
            checkEq("nodes_norm_loaded_rows", 1, normTable.size())
            val onDiskNorm = HiveStore.loadNodes(normDir).firstOrNull { it["node_id"] == bId }
            checkEq("nodes_norm_disk_link_unknown", "unknown", onDiskNorm?.get("link_status"))
            checkEq("nodes_norm_disk_session_none", "none", onDiskNorm?.get("session_status"))
            checkEq("nodes_norm_disk_link_down_false", false, onDiskNorm?.get("link_down"))
            checkEq("nodes_norm_disk_last_auth_zero", 0L, HiveJson.asLong(onDiskNorm?.get("last_auth_ms")))
            checkEq("nodes_norm_disk_last_seen_zero", 0L, HiveJson.asLong(onDiskNorm?.get("last_seen_at")))
            checkEq("nodes_norm_disk_received_zero", 0L, HiveJson.asLong(onDiskNorm?.get("received_at")))
            normFile.setLastModified(now - 86_400_000L)
            val cleanMtime = normFile.lastModified()
            HiveNodeTable(aId, trust, nowFn = { now + 5_000L }, dataDir = normDir)
            checkEq("nodes_norm_no_rewrite_when_clean", cleanMtime, normFile.lastModified())
            checkEq("nodes_norm_noop_second_load_size", 1, HiveStore.loadNodes(normDir).size)

            // 目录不存在时不顺手建
            val missingDir = File(dir, "nodes-missing")
            check("nodes_missing_dir_absent_before", !missingDir.exists())
            HiveNodeTable(aId, trust, nowFn = { now }, dataDir = missingDir)
            check("nodes_missing_dir_not_created", !missingDir.exists())

            // 直连邻居 90s suspect 时，经它看的 relayed 行也变 unknown
            val t2 = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = File(dir, "d2"))
            t2.mergeEnvelope(env(sB1, bId, 0), bId, now)
            t2.mergeEnvelope(env(stmt(c, cId, 1, "书房电脑"), bId, 1), bId, now)
            val rows91 = t2.effectiveRows(now + 91_000L)
            checkEq("nodes_relay_suspect_b_suspect", "suspect", rows91.firstOrNull { it["node_id"] == bId }?.get("link_status"))
            checkEq("nodes_relay_suspect_c_unknown", "unknown", rows91.firstOrNull { it["node_id"] == cId }?.get("node_status"))
            check(
                "nodes_relay_suspect_c_not_fresh",
                rows91.firstOrNull { it["node_id"] == cId }?.get("statement_fresh") == false
            )

            // TTL 过期 → node_status unknown
            val rowsExpired = restored.effectiveRows(now + 300_001L)
            val bExpired = rowsExpired.firstOrNull { it["node_id"] == bId }
            checkEq("nodes_restore_ttl_expired_unknown", "unknown", bExpired?.get("node_status"))
            checkEq("nodes_restore_ttl_expired_not_fresh", false, bExpired?.get("statement_fresh"))

            // clear 后落盘为空
            restored.clear()
            checkEq("nodes_clear_persists_empty", 0, HiveStore.loadNodes(dataDir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testCapsMerge() {
        val dir = tempDir("hive-caps-merge")
        try {
            val now = 1_797_400_300_000L
            val aId = "11111111-1111-4111-8111-111111111111"
            val bId = "22222222-2222-4222-8222-222222222222"
            val b = makeKey(bId)
            val inputs = HiveCapsInputs(
                cameraPermission = true, recordAudioPermission = true,
                cameraHardware = true, microphoneHardware = true
            )
            val caps1 = HiveCaps.build(inputs, 1)
            val caps2 = HiveCaps.build(inputs, 2)
            val caps3 = HiveCaps.build(inputs, 3)
            val caps4 = HiveCaps.build(inputs, 4)
            val d1 = caps1["caps_digest"] as String
            val d2 = caps2["caps_digest"] as String
            val d3 = caps3["caps_digest"] as String
            val d4 = caps4["caps_digest"] as String
            val trust = TrustStore(File(dir, "trust"))
            trust.upsertTrusted(
                linkedMapOf(
                    "peer_node_id" to bId,
                    "peer_identity_public_key" to b.pubB64,
                    "key_fingerprint" to b.fp,
                    "key_version" to 1,
                    "paired_at" to now - 1000,
                    "peer_name" to "PC-Hive",
                    "peer_certificate_pem" to b.certPem,
                    "peer_address" to "192.168.27.123",
                    "peer_port" to 8940
                )
            )
            val logs = ArrayList<String>()
            val dataDir = File(dir, "hive-data")
            val table = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = dataDir, log = { logs.add(it) })

            fun stmt(counter: Long, caps: Map<String, Any?>): LinkedHashMap<String, Any?> =
                HiveStatements.signStatement(
                    b.priv, b.pubB64, b.fp, bId, "9b7e5d3c1a2f4e6d8c0b2a4f6e8d0c2b",
                    counter, "PC-Hive", "ready", 1, caps, now - 1000, now + 299_000
                )
            fun env(st: Map<String, Any?>): LinkedHashMap<String, Any?> =
                linkedMapOf(
                    "statement" to HiveJson.deepCopy(st),
                    "relayed_by" to bId,
                    "hops" to 0L,
                    "observed_at" to now,
                    "source_node_id" to bId
                )

            // 1) 首次声明 rev1 接受 → pending 取回
            checkEq("caps_decl_first_accepted", "accepted", table.mergeEnvelope(env(stmt(1, caps1)), bId, now).status)
            var row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_decl_row_rev1", 1, row?.get("caps_revision"))
            checkEq("caps_decl_row_digest1", d1, row?.get("caps_digest"))
            checkEq("caps_decl_no_conflict", false, row?.get("caps_conflict"))
            checkEq("caps_pending_after_first", 1, table.pendingCaps(bId)?.revision)
            check("caps_verified_initially_null", table.peerCapsOf(bId) == null)

            // 2) 四项校验全过 → 更新并清 pending
            val okRes = table.applyCaps(bId, caps1, expected = table.pendingCaps(bId))
            checkEq("caps_apply_ok_status", "updated", okRes.status)
            check("caps_apply_ok_all_checks", okRes.checks.size == 4 && okRes.checks.values.all { it })
            check("caps_apply_ok_pending_cleared", table.pendingCaps(bId) == null)
            checkEq("caps_apply_ok_verified_rev", 1, table.peerCapsOf(bId)?.revision)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_apply_ok_verified_field", 1, row?.get("caps_verified_revision"))
            checkEq("caps_apply_ok_conflict_false", false, row?.get("caps_conflict"))

            // 3) 四项校验分别失败的纯函数分支
            val tampered = HiveJson.deepCopyMap(caps2)
            val svc = HiveJson.asMap(tampered["services"])?.let { LinkedHashMap(it) }
            if (svc != null) {
                svc["vision.camera"] = linkedMapOf("state" to "unavailable", "tampered" to true)
                tampered["services"] = svc
            }
            val vSelf = HiveCaps.validateRemoteCaps(tampered, 2, d2, 1)
            check(
                "caps_check_digest_self_fail",
                !vSelf.first && vSelf.second["digest_self_consistent"] == false &&
                    vSelf.second["digest_matches_declaration"] == true &&
                    vSelf.second["revision_matches_declaration"] == true &&
                    vSelf.second["schema_matches_declaration"] == true
            )
            val wrongDigest = "sha256:" + "0".repeat(64)
            val vDigest = HiveCaps.validateRemoteCaps(caps2, 2, wrongDigest, 1)
            check(
                "caps_check_digest_decl_fail",
                !vDigest.first && vDigest.second["digest_self_consistent"] == true &&
                    vDigest.second["digest_matches_declaration"] == false &&
                    vDigest.second["revision_matches_declaration"] == true
            )
            val vRev = HiveCaps.validateRemoteCaps(caps2, 3, d2, 1)
            check(
                "caps_check_rev_fail",
                !vRev.first && vRev.second["digest_self_consistent"] == true &&
                    vRev.second["digest_matches_declaration"] == true &&
                    vRev.second["revision_matches_declaration"] == false &&
                    vRev.second["schema_matches_declaration"] == true
            )
            val vSchema = HiveCaps.validateRemoteCaps(caps2, 2, d2, 2)
            check(
                "caps_check_schema_fail",
                !vSchema.first && vSchema.second["schema_matches_declaration"] == false &&
                    vSchema.second["revision_matches_declaration"] == true
            )

            // 4) 更高 rev2 声明 → pending；取回校验不符 → conflict 且保留旧值
            checkEq("caps_decl_rev2_accepted", "accepted", table.mergeEnvelope(env(stmt(2, caps2)), bId, now).status)
            checkEq("caps_pending_rev2", 2, table.pendingCaps(bId)?.revision)
            val conflictRes = table.applyCaps(bId, tampered, expected = table.pendingCaps(bId))
            checkEq("caps_apply_tampered_conflict", "conflict", conflictRes.status)
            check("caps_apply_tampered_self_false", conflictRes.checks["digest_self_consistent"] == false)
            check("caps_apply_tampered_pending_cleared", table.pendingCaps(bId) == null)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_conflict_flag_set", true, row?.get("caps_conflict"))
            checkEq("caps_conflict_keeps_old_verified", 1, row?.get("caps_verified_revision"))
            checkEq("caps_conflict_keeps_declared_rev2", 2, row?.get("caps_revision"))

            // 5) 同 revision 异 digest（声明间）→ conflict 不选边
            val caps2Alt = HiveCaps.build(inputs.copy(notificationsEnabled = false), 2)
            check("caps_alt_digest_differs", (caps2Alt["caps_digest"] as String) != d2)
            checkEq("caps_decl_rev2_alt_accepted", "accepted", table.mergeEnvelope(env(stmt(3, caps2Alt)), bId, now).status)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_same_rev_alt_digest_conflict", true, row?.get("caps_conflict"))
            checkEq("caps_same_rev_alt_keeps_accepted_digest", d2, row?.get("caps_digest"))
            check("caps_same_rev_alt_logged", logs.any { it.contains("能力表冲突") })

            // 6) 更小 revision 丢弃，不覆盖已接受摘要
            checkEq("caps_decl_old_rev_accepted_statement", "accepted", table.mergeEnvelope(env(stmt(4, caps1)), bId, now).status)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_old_rev_ignored", 2, row?.get("caps_revision"))
            checkEq("caps_old_rev_keeps_digest", d2, row?.get("caps_digest"))

            // 7) 合法更高 rev3 → pending；四项全过清 conflict
            checkEq("caps_decl_rev3_accepted", "accepted", table.mergeEnvelope(env(stmt(5, caps3)), bId, now).status)
            checkEq("caps_pending_rev3", 3, table.pendingCaps(bId)?.revision)
            val ok3 = table.applyCaps(bId, caps3, expected = table.pendingCaps(bId))
            checkEq("caps_apply_rev3_updated", "updated", ok3.status)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_higher_rev_clears_conflict", false, row?.get("caps_conflict"))
            checkEq("caps_verified_rev3", 3, row?.get("caps_verified_revision"))
            check("caps_log_contains_update_rev3", logs.any { it.contains("caps 更新") })
            check("caps_log_update_rev3_format", logs.any { it.startsWith("[hive] caps 更新 ") && it.endsWith(" rev=3") })

            // 8) 同 revision 同 digest → 忽略；同 revision 异 digest → conflict
            checkEq("caps_decl_same_rev_same_digest", "accepted", table.mergeEnvelope(env(stmt(6, caps3)), bId, now).status)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_same_rev_same_digest_no_conflict", false, row?.get("caps_conflict"))
            check("caps_same_rev_same_digest_no_pending", table.pendingCaps(bId) == null)
            val caps3Alt = HiveCaps.build(inputs.copy(notificationsEnabled = false), 3)
            checkEq("caps_decl_same_rev_diff_digest", "accepted", table.mergeEnvelope(env(stmt(7, caps3Alt)), bId, now).status)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_same_rev_diff_digest_conflict", true, row?.get("caps_conflict"))
            checkEq("caps_same_rev_diff_digest_keeps", d3, row?.get("caps_digest"))

            // 9) 过期 expected → stale，不更新
            checkEq("caps_decl_rev4_accepted", "accepted", table.mergeEnvelope(env(stmt(8, caps4)), bId, now).status)
            val staleRes = table.applyCaps(bId, caps3, expected = HiveCapsSummary(3, d3, 1))
            checkEq("caps_apply_stale_status", "stale", staleRes.status)
            check("caps_apply_stale_pending_kept", table.pendingCaps(bId)?.revision == 4)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_apply_stale_verified_kept", 3, row?.get("caps_verified_revision"))

            // 10) 取回 revision 与声明不一致 → conflict 不覆盖
            val revMismatch = table.applyCaps(bId, caps3, expected = table.pendingCaps(bId))
            checkEq("caps_apply_rev_mismatch_conflict", "conflict", revMismatch.status)
            check("caps_apply_rev_mismatch_check", revMismatch.checks["revision_matches_declaration"] == false)
            row = table.effectiveRows(now).firstOrNull { it["node_id"] == bId }
            checkEq("caps_rev_mismatch_no_overwrite", 3, row?.get("caps_verified_revision"))

            // 11) 落盘恢复：caps 摘要/冲突标记保留
            val restored = HiveNodeTable(aId, trust, nowFn = { now }, dataDir = dataDir)
            checkEq("caps_restore_declared_rev4", 4, restored.declaredCapsOf(bId)?.revision)
            checkEq("caps_restore_digest", d4, restored.declaredCapsOf(bId)?.digest)
            checkEq("caps_restore_verified_rev3", 3, restored.peerCapsOf(bId)?.revision)
            checkEq(
                "caps_restore_conflict_flag",
                true,
                restored.effectiveRows(now).firstOrNull { it["node_id"] == bId }?.get("caps_conflict")
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testPairing() {
        var now = 1_797_400_100_000L
        val aId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val bId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val cId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val a = makeKey(aId)
        val b = makeKey(bId)
        val c = makeKey(cId)
        val nonceA = "00112233445566778899aabbccddeeff"

        fun newManager(
            km: KeyMaterial,
            id: String,
            name: String,
            mainPort: Int,
            trustLog: MutableList<Map<String, Any?>>,
            onChange: () -> Unit = {}
        ): HivePairingManager = HivePairingManager(
            selfNodeId = id,
            nameProvider = { name },
            selfKeyVersion = 1,
            selfPublicKeyB64 = km.pubB64,
            selfFingerprint = km.fp,
            selfCertPem = km.certPem,
            mainPortProvider = { mainPort },
            privateKey = km.priv,
            trustWriter = { trustLog.add(it) },
            onChange = onChange,
            nowFn = { now }
        )

        fun beginPayload(aKm: KeyMaterial, aNode: String, code: String): LinkedHashMap<String, Any?> = linkedMapOf(
            "code" to code,
            "proto" to HiveCrypto.PROTO,
            "node_id" to aNode,
            "name" to "客厅手机",
            "identity_public_key" to aKm.pubB64,
            "key_fingerprint" to aKm.fp,
            "key_version" to 1,
            "nonce_a" to nonceA,
            "identity_certificate" to aKm.certPem,
            "main_port" to 8940
        )

        // ---- 窗口关闭/过期 ----
        val log0 = ArrayList<Map<String, Any?>>()
        val bm0 = newManager(b, bId, "客厅电脑", 8950, log0)
        expectHiveError("pair_begin_window_closed_410", 410) { bm0.pairBegin("1.1.1.1", beginPayload(a, aId, "123456")) }

        val opened0 = bm0.openWindow(120)
        val code0 = opened0["code"] as String
        check("pair_code_is_6_digits", Regex("^[0-9]{6}$").matches(code0))
        check("pair_window_open", bm0.windowOpen(now))
        val wrongCode = if (code0 == "000000") "111111" else "000000"
        expectHiveError("pair_begin_wrong_code_400", 400) { bm0.pairBegin("1.1.1.1", beginPayload(a, aId, wrongCode)) }
        expectHiveError("pair_begin_non_6digit_400", 400) { bm0.pairBegin("1.1.1.1", beginPayload(a, aId, "12345")) }
        bm0.closeWindow()
        check("pair_window_closed_after_close", !bm0.windowOpen(now))

        // ---- 错 5 次锁 60 秒，锁定期 429 ----
        val bmLock = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeLock = bmLock.openWindow(120)["code"] as String
        val wrong = if (codeLock == "000000") "111111" else "000000"
        repeat(5) {
            expectHiveError("pair_wrong_code_attempt_${it + 1}_400", 400) {
                bmLock.pairBegin("2.2.2.2", beginPayload(a, aId, wrong))
            }
        }
        check("pair_lock_remaining_positive", bmLock.rateLimiter.remainingLockMs("2.2.2.2", now) > 0)
        try {
            bmLock.pairBegin("2.2.2.2", beginPayload(a, aId, codeLock))
            check("pair_locked_returns_429", false, "未抛出")
        } catch (e: HiveException) {
            check("pair_locked_returns_429", e.status == 429 && e.retryable, "status=${e.status} retryable=${e.retryable}")
        }
        now += 60_001L
        checkEq("pair_lock_expired_after_60s", 0L, bmLock.rateLimiter.remainingLockMs("2.2.2.2", now))
        val afterUnlock = bmLock.pairBegin("2.2.2.2", beginPayload(a, aId, codeLock))
        check("pair_correct_code_after_unlock_ok", HiveCrypto.validateUuid4(afterUnlock["pair_id"]))

        // ---- 窗口 120 秒过期 ----
        val bmExpire = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeExpire = bmExpire.openWindow(120)["code"] as String
        now += 121_000L
        check("pair_window_tick_expires", bmExpire.tick(now))
        expectHiveError("pair_begin_after_window_expired_410", 410) {
            bmExpire.pairBegin("3.3.3.3", beginPayload(a, aId, codeExpire))
        }

        // ---- RateLimiter 单测：每 IP 10 次/分、全局 60 次/分 ----
        val limiterIp = PairRateLimiter(perIpLimit = 10, globalLimit = 60, wrongLimit = 100)
        for (i in 0 until 10) limiterIp.checkAndRecord("9.9.9.9", now + i)
        expectHiveError("rate_limit_per_ip_11th_429", 429) { limiterIp.checkAndRecord("9.9.9.9", now + 10) }
        val limiterGlobal = PairRateLimiter(perIpLimit = 100, globalLimit = 60, wrongLimit = 100)
        for (i in 0 until 60) limiterGlobal.checkAndRecord("10.0.0.$i", now)
        expectHiveError("rate_limit_global_61st_429", 429) { limiterGlobal.checkAndRecord("10.0.0.99", now) }

        // ---- B 侧完整配对：双方确认才写信任，409 不消耗 pair_id ----
        val logB = ArrayList<Map<String, Any?>>()
        var changesB = 0
        val bmB = newManager(b, bId, "客厅电脑", 8950, logB) { changesB++ }
        val codeB = bmB.openWindow(120)["code"] as String
        bmB.setPairPort(45678)
        checkEq("pair_port_exposed", 45678, bmB.currentPairPort())
        val payloadB = beginPayload(a, aId, codeB)
        val resp = bmB.pairBegin("192.168.27.123", payloadB)
        val pairId = resp["pair_id"] as String
        val nonceB = resp["nonce_b"] as String
        check("pair_id_lower_uuid4", HiveCrypto.validateUuid4(pairId))
        check("nonce_b_hex32", HiveCrypto.isNonce(nonceB))
        val peerSelf = HiveJson.asMap(resp["peer"]) ?: emptyMap()
        checkEq("pair_begin_peer_node", bId, peerSelf["node_id"])
        checkEq("pair_begin_peer_main_port", 8950L, HiveJson.asLong(peerSelf["main_port"]))
        check("pair_begin_peer_has_cert", (peerSelf["identity_certificate"] as? String)?.contains("BEGIN CERTIFICATE") == true)
        val aEcho = HiveJson.asMap(resp["a"]) ?: emptyMap()
        checkEq("pair_begin_a_echo", aId, aEcho["node_id"])
        check("pair_begin_expires_in_positive", (HiveJson.asLong(resp["expires_in"]) ?: 0L) >= 1L)
        val bCopy = HiveJson.asMap(resp["b"]) ?: emptyMap()
        checkEq("pair_begin_b_same_as_peer", peerSelf["key_fingerprint"], bCopy["key_fingerprint"])

        // 6 位码一次性：同一码再次 begin → 410（码已用）
        expectHiveError("pair_code_one_time_410", 410) {
            bmB.pairBegin("192.168.27.123", LinkedHashMap(payloadB).apply { put("code", codeB) })
        }

        val pendingView = bmB.pendingViews(now).firstOrNull { it["pair_id"] == pairId }
        check("pair_pending_visible", pendingView != null)
        checkEq("pair_pending_sas_format", true, Regex("^[0-9A-F]{4}-[0-9A-F]{4}$").matches(pendingView?.get("sas") as? String ?: ""))
        val ctx = HivePairContext.build(
            proto = HiveCrypto.PROTO,
            pairId = pairId,
            aNodeId = aId,
            bNodeId = bId,
            aKeyFingerprint = a.fp,
            bKeyFingerprint = b.fp,
            nonceA = nonceA,
            nonceB = nonceB
        )
        checkEq("pair_sas_matches_context", HiveCrypto.computeSas(ctx), pendingView?.get("sas"))
        val sigA = HiveCrypto.signPairContext(a.priv, ctx)

        expectHiveError("pair_accept_bad_sig_a_403", 403) {
            bmB.pairAccept("192.168.27.123", mapOf("pair_id" to pairId, "sig_a" to "AAAA", "confirmed" to true))
        }
        // 请求里带 confirmed:true 不算本机确认 → 409 retryable，pair_id 不消耗
        try {
            bmB.pairAccept("192.168.27.123", mapOf("pair_id" to pairId, "sig_a" to sigA, "confirmed" to true))
            check("pair_accept_not_confirmed_409", false, "未抛出")
        } catch (e: HiveException) {
            check("pair_accept_not_confirmed_409", e.status == 409 && e.retryable == true, "status=${e.status} retryable=${e.retryable}")
        }
        check("pair_accept_409_no_trust_written", logB.isEmpty())
        check("pair_accept_409_keeps_pending", bmB.pendingViews(now).any { it["pair_id"] == pairId })

        val confirmed = bmB.confirmPending(pairId)
        checkEq("pair_confirm_pending_flag", true, confirmed["confirmed"])
        val acceptResp = bmB.pairAccept("192.168.27.123", mapOf("pair_id" to pairId, "sig_a" to sigA, "confirmed" to true))
        checkEq("pair_accept_success_accepted", true, acceptResp["accepted"])
        val sigB = acceptResp["sig_b"] as String
        check("pair_sig_b_verifies", HiveCrypto.verifyPairContextSignature(b.pair.public, ctx, sigB))
        checkEq("pair_trust_written_once", 1, logB.size)
        val tr = logB[0]
        checkEq("pair_trust_peer_node", aId, tr["peer_node_id"])
        checkEq("pair_trust_pub", a.pubB64, tr["peer_identity_public_key"])
        checkEq("pair_trust_fp", a.fp, tr["key_fingerprint"])
        checkEq("pair_trust_key_version", 1, tr["key_version"])
        checkEq("pair_trust_name", "客厅手机", tr["peer_name"])
        checkEq("pair_trust_address", "192.168.27.123", tr["peer_address"])
        checkEq("pair_trust_port", 8940, tr["peer_port"])
        check("pair_trust_cert", (tr["peer_certificate_pem"] as? String)?.contains("BEGIN CERTIFICATE") == true)
        check("pair_pending_cleared_after_success", bmB.pendingViews(now).isEmpty())
        expectHiveError("pair_accept_replay_410", 410) {
            bmB.pairAccept("192.168.27.123", mapOf("pair_id" to pairId, "sig_a" to sigA, "confirmed" to true))
        }
        expectHiveError("pair_accept_unknown_pair_id_410", 410) {
            bmB.pairAccept("192.168.27.123", mapOf("pair_id" to HiveCrypto.generateUuid4Lower(), "sig_a" to sigA))
        }
        expectHiveError("pair_accept_missing_params_400", 400) { bmB.pairAccept("1.1.1.1", emptyMap()) }

        // 写信任记录等价于 TrustStore 后字段齐全（含 trust_status/revoked_at/note/allowed_ops）
        val tDir = tempDir("hive-pair-trust")
        try {
            val trustStore = TrustStore(tDir)
            val stored = trustStore.upsertTrusted(tr)
            checkEq("pair_truststore_trusted", "trusted", stored["trust_status"])
            check("pair_truststore_revoked_null", stored.containsKey("revoked_at") && stored["revoked_at"] == null)
            check("pair_truststore_allowed_ops_empty", (stored["allowed_ops"] as? List<*>)?.isEmpty() == true)
            check("pair_truststore_note", stored.containsKey("note"))
        } finally {
            tDir.deleteRecursively()
        }

        // ---- cancel 后 accept → 410；cancel 不存在 → 410 ----
        val bmCancel = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeCancel = bmCancel.openWindow(120)["code"] as String
        val respCancel = bmCancel.pairBegin("192.168.27.123", beginPayload(a, aId, codeCancel))
        val cancelId = respCancel["pair_id"] as String
        val cancelResp = bmCancel.pairCancel("192.168.27.123", mapOf("pair_id" to cancelId))
        checkEq("pair_cancel_ok", true, cancelResp["cancelled"])
        expectHiveError("pair_accept_after_cancel_410", 410) {
            bmCancel.pairAccept("192.168.27.123", mapOf("pair_id" to cancelId, "sig_a" to "x"))
        }
        expectHiveError("pair_cancel_unknown_410", 410) {
            bmCancel.pairCancel("192.168.27.123", mapOf("pair_id" to HiveCrypto.generateUuid4Lower()))
        }

        // ---- 窗口过期后 accept → 410 ----
        val bmLate = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeLate = bmLate.openWindow(120)["code"] as String
        val respLate = bmLate.pairBegin("192.168.27.123", beginPayload(a, aId, codeLate))
        val lateId = respLate["pair_id"] as String
        val lateNonceB = respLate["nonce_b"] as String
        val lateCtx = HivePairContext.build(HiveCrypto.PROTO, lateId, aId, bId, a.fp, b.fp, nonceA, lateNonceB)
        val lateSigA = HiveCrypto.signPairContext(a.priv, lateCtx)
        bmLate.confirmPending(lateId)
        now += 121_000L
        expectHiveError("pair_accept_after_expiry_410", 410) {
            bmLate.pairAccept("192.168.27.123", mapOf("pair_id" to lateId, "sig_a" to lateSigA, "confirmed" to true))
        }

        // ---- A 侧（MU 发起）：TLS 指纹固定、409 重试不消耗、验 sig_b 才写信任 ----
        val logA = ArrayList<Map<String, Any?>>()
        val amA = newManager(a, aId, "客厅手机", 8940, logA)
        val bmForA = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeForA = bmForA.openWindow(120)["code"] as String
        val beginRespForA = bmForA.pairBegin("127.0.0.1", beginPayload(a, aId, codeForA))
        val pairIdA = beginRespForA["pair_id"] as String

        // TLS 证书指纹不匹配 → 403，不登记 outgoing
        expectHiveError("pair_a_tls_fp_mismatch_403", 403) {
            amA.acceptBeginResponse(
                beginRespForA, "127.0.0.1", 45678, c.fp, b.certPem, nonceA, null, now
            )
        }
        check("pair_a_fp_mismatch_no_outgoing", amA.outgoingViews(now).isEmpty())

        val outView = amA.acceptBeginResponse(
            beginRespForA, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now
        )
        checkEq("pair_a_outgoing_awaiting", "awaiting_confirm", outView["state"])
        val sasB = bmForA.pendingViews(now).first()["sas"]
        checkEq("pair_a_sas_matches_b", sasB, outView["sas"])

        val sigAFromA = amA.confirmOutgoing(pairIdA)
        expectHiveError("pair_a_b_later_409", 409) {
            bmForA.pairAccept("127.0.0.1", mapOf("pair_id" to pairIdA, "sig_a" to sigAFromA, "confirmed" to true))
        }
        val waitingView = amA.markOutgoingWaitingPeer(pairIdA)
        checkEq("pair_a_waiting_peer_state", "waiting_peer_confirm", waitingView?.get("state"))
        // 409 后 pair_id 仍可用：B 确认后再 accept 成功
        bmForA.confirmPending(pairIdA)
        val successB = bmForA.pairAccept("127.0.0.1", mapOf("pair_id" to pairIdA, "sig_a" to sigAFromA, "confirmed" to true))
        val sigBForA = successB["sig_b"] as String
        val trustedView = amA.completeOutgoing(pairIdA, sigBForA, now)
        checkEq("pair_a_trusted_state", "trusted", trustedView["state"])
        checkEq("pair_a_trust_written_once", 1, logA.size)
        val trA = logA[0]
        checkEq("pair_a_trust_peer_node", bId, trA["peer_node_id"])
        checkEq("pair_a_trust_port_is_main_port", 8950, trA["peer_port"])
        checkEq("pair_a_trust_address", "127.0.0.1", trA["peer_address"])
        check("pair_a_trust_cert", (trA["peer_certificate_pem"] as? String)?.contains("BEGIN CERTIFICATE") == true)

        // sig_b 验不过 → 403 且不写信任
        val bmBadSig = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val codeBadSig = bmBadSig.openWindow(120)["code"] as String
        val beginBad = bmBadSig.pairBegin("127.0.0.1", beginPayload(a, aId, codeBadSig))
        val pairBadId = beginBad["pair_id"] as String
        val logBadA = ArrayList<Map<String, Any?>>()
        val amBad = newManager(a, aId, "客厅手机", 8940, logBadA)
        amBad.acceptBeginResponse(beginBad, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now)
        val badSigA = amBad.confirmOutgoing(pairBadId)
        bmBadSig.confirmPending(pairBadId)
        val badResp = bmBadSig.pairAccept("127.0.0.1", mapOf("pair_id" to pairBadId, "sig_a" to badSigA, "confirmed" to true))
        val badSigB = (badResp["sig_b"] as String).let { s ->
            val bytes = Base64.getDecoder().decode(s)
            bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
            Base64.getEncoder().encodeToString(bytes)
        }
        expectHiveError("pair_a_bad_sig_b_403", 403) { amBad.completeOutgoing(pairBadId, badSigB, now) }
        check("pair_a_bad_sig_b_no_trust", logBadA.isEmpty())
        checkEq("pair_a_bad_sig_b_failed_state", "failed", amBad.outgoingState(pairBadId))

        // 400/403 标 failed；410 标 expired；取消标 cancelled
        val logMisc = ArrayList<Map<String, Any?>>()
        val amMisc = newManager(a, aId, "客厅手机", 8940, logMisc)
        val bmMisc = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val cMisc = bmMisc.openWindow(120)["code"] as String
        val rMisc = bmMisc.pairBegin("127.0.0.1", beginPayload(a, aId, cMisc))
        val pidMisc = rMisc["pair_id"] as String
        amMisc.acceptBeginResponse(rMisc, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now)
        amMisc.confirmOutgoing(pidMisc)
        amMisc.markOutgoingFailure(pidMisc, 403, "拒绝")
        checkEq("pair_a_error_403_failed", "failed", amMisc.outgoingState(pidMisc))
        val bmMisc2 = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val cMisc2 = bmMisc2.openWindow(120)["code"] as String
        val rMisc2 = bmMisc2.pairBegin("127.0.0.1", beginPayload(a, aId, cMisc2))
        val pidMisc2 = rMisc2["pair_id"] as String
        amMisc.acceptBeginResponse(rMisc2, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now)
        amMisc.markOutgoingFailure(pidMisc2, 410, "过期")
        checkEq("pair_a_error_410_expired", "expired", amMisc.outgoingState(pidMisc2))
        val bmMisc3 = newManager(b, bId, "客厅电脑", 8950, ArrayList())
        val cMisc3 = bmMisc3.openWindow(120)["code"] as String
        val rMisc3 = bmMisc3.pairBegin("127.0.0.1", beginPayload(a, aId, cMisc3))
        val pidMisc3 = rMisc3["pair_id"] as String
        amMisc.acceptBeginResponse(rMisc3, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now)
        amMisc.cancelOutgoing(pidMisc3)
        checkEq("pair_a_cancel_state", "cancelled", amMisc.outgoingState(pidMisc3))

        // pair/begin 响应 peer 公钥与指纹不自洽 → 400
        val badPeer = LinkedHashMap(beginRespForA)
        val peerCopy = LinkedHashMap(HiveJson.asMap(badPeer["peer"]) ?: emptyMap())
        peerCopy["key_fingerprint"] = c.fp
        badPeer["peer"] = peerCopy
        expectHiveError("pair_a_begin_peer_inconsistent_400", 400) {
            newManager(a, aId, "客厅手机", 8940, ArrayList()).acceptBeginResponse(
                badPeer, "127.0.0.1", 45678, b.fp, b.certPem, nonceA, null, now
            )
        }
    }
    private fun testSessionAndBackoff() {
        val t0 = 1_797_400_000_000L
        val s1 = HiveSessionPolicy(t0)
        checkEq("session_first_request_ok", HiveSessionDecision.OK, s1.onIncoming(t0 + 1_000L))
        checkEq("session_idle_599s_ok", HiveSessionDecision.OK, s1.onIncoming(t0 + 600_000L))
        checkEq("session_idle_10min_close", HiveSessionDecision.IDLE_CLOSE, s1.onIncoming(t0 + 1_200_001L))
        checkEq("session_idle_deadline", t0 + 1_200_000L, s1.idleDeadlineMs())

        val s2 = HiveSessionPolicy(t0, lastRequestAtMs = t0 + 14_390_000L)
        checkEq("session_under_4h_ok", HiveSessionDecision.OK, s2.onIncoming(t0 + 14_399_000L))
        checkEq("session_over_4h_401", HiveSessionDecision.MAX_AGE_UNAUTHORIZED, s2.onIncoming(t0 + 14_400_001L))
        checkEq("session_max_age_deadline", t0 + 14_400_000L, s2.maxAgeDeadlineMs())
        check("session_needs_reconnect_over_4h", s2.needsReconnectMaxAge(t0 + 14_400_001L))
        check("session_should_close_idle", HiveSessionPolicy(t0).shouldCloseIdle(t0 + 600_001L))

        val backoff = HiveBackoffPolicy()
        val seq = LongArray(7) { backoff.onFailure() }
        checkEq("backoff_sequence", listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), seq.toList())
        backoff.onSuccess()
        checkEq("backoff_reset_after_success", 1_000L, backoff.onFailure())
        checkEq("backoff_bye_wait_2s", 2_000L, backoff.onBye())
        checkEq("backoff_after_bye_2s", 2_000L, backoff.onFailure())

        checkEq("link_relayed_unknown", "unknown", computeLinkStatus(false, false, t0, t0))
        checkEq("link_down_flag", "down", computeLinkStatus(true, true, t0, t0))
        checkEq("link_no_traffic_unknown", "unknown", computeLinkStatus(true, false, null, t0))
        checkEq("link_89s_up", "up", computeLinkStatus(true, false, t0, t0 + 89_999L))
        checkEq("link_90s_suspect", "suspect", computeLinkStatus(true, false, t0, t0 + 90_000L))
        checkEq("link_179s_suspect", "suspect", computeLinkStatus(true, false, t0, t0 + 179_999L))
        checkEq("link_180s_down", "down", computeLinkStatus(true, false, t0, t0 + 180_000L))
        checkEq("link_recent_up", "up", computeLinkStatus(true, false, t0 + 180_000L, t0 + 180_001L))
    }
    private fun testOps() {
        val base = 1_797_500_000_000L
        val peerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val peerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

        val allEvents: List<EventView> = (0 until 60).map { i ->
            val video = (i % 2 == 0)
            EventView(
                id = "evt-" + i.toString().padStart(2, '0'),
                createdAtMs = base + i * 1000L,
                durationMs = 1_000L + i * 10L,
                sizeBytes = 50_000L + i,
                trigger = if (video) "motion" else "voice",
                videoWidth = if (video) 1280 else 0,
                videoHeight = if (video) 720 else 0,
                faceCount = if (i == 58) 2 else if (video) 0 else null,
                faceName = if (i == 58) "张三" else null,
                speakerName = if (i == 58) "李四" else null,
                personCount = if (i == 58) 3 else null,
                aiLabel = if (i == 58) "有活动 62%" else null
            )
        }
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()
        )
        val thumbFor: (String) -> ByteArray? = { id -> if (id == "evt-58") jpeg else null }

        // ---- 协议：/ops 不再保留；裸 JSON 与轻信封两种请求体都可解包 ----
        check("ops_path_not_reserved", !HiveProtocol.isReservedMainPath(HiveProtocol.PATH_OPS))
        val bareOps = HiveProtocol.parseBodyBytes(
            """{"op":"events.list","args":{"limit":1}}""".toByteArray(Charsets.UTF_8)
        )
        val envelopeOps = HiveProtocol.parseBodyBytes(HiveJson.toBytes(HiveProtocol.envelope(
            linkedMapOf("op" to "events.list", "args" to linkedMapOf("limit" to 1L))
        )))
        checkEq("ops_body_bare_op", "events.list", bareOps["op"])
        checkEq("ops_body_envelope_op", "events.list", envelopeOps["op"])
        check("ops_body_both_args_object", HiveJson.asMap(bareOps["args"]) != null &&
            HiveJson.asMap(envelopeOps["args"]) != null)

        // ---- 未授权 403：缺 list / 缺 thumb，message 写明缺哪个 op ----
        val auditAuth = ArrayList<Map<String, Any?>>()
        val opsNoAuth = HiveOps(
            clock = { base },
            trustOps = { emptyList() },
            events = { allEvents },
            thumb = thumbFor,
            audit = { auditAuth.add(it) }
        )
        val rNoList = opsNoAuth.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        check("ops_noauth_list_403", rNoList is OpsReply.Error && rNoList.code == "forbidden" && rNoList.status == 403)
        check("ops_noauth_list_msg", ((rNoList as? OpsReply.Error)?.message ?: "").contains("events.list"))
        val rNoThumb = opsNoAuth.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58"))
        check("ops_noauth_thumb_403", rNoThumb is OpsReply.Error && rNoThumb.code == "forbidden" && rNoThumb.status == 403)
        check("ops_noauth_thumb_msg", ((rNoThumb as? OpsReply.Error)?.message ?: "").contains("events.thumb"))
        checkEq("ops_noauth_audit_two", 2, auditAuth.size)
        check("ops_noauth_audited_forbidden", auditAuth.all {
            it["event"] == "ops" && it["ok"] == false && it["error"] == "forbidden"
        })

        val opsOnlyThumb = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_THUMB) },
            events = { allEvents },
            thumb = thumbFor
        )
        val rMissingList = opsOnlyThumb.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        check("ops_missing_list_403", rMissingList is OpsReply.Error && rMissingList.code == "forbidden" &&
            rMissingList.message.contains("events.list"))
        val rThumbAllowed = opsOnlyThumb.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58"))
        check("ops_thumb_allowed_ok", rThumbAllowed is OpsReply.Binary)

        val opsOnlyList = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST) },
            events = { allEvents },
            thumb = thumbFor
        )
        val rMissingThumb = opsOnlyList.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58"))
        check("ops_missing_thumb_403", rMissingThumb is OpsReply.Error && rMissingThumb.code == "forbidden" &&
            rMissingThumb.message.contains("events.thumb"))

        // ---- events.list：默认 20、倒序、字段齐全、无路径、kind 派生 ----
        val auditList = ArrayList<Map<String, Any?>>()
        val ops = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST, HiveOpsProtocol.OP_EVENTS_THUMB) },
            events = { allEvents },
            thumb = thumbFor,
            audit = { auditList.add(it) }
        )
        fun listResult(reply: OpsReply): LinkedHashMap<String, Any?>? =
            (reply as? OpsReply.Json)?.result
        fun listItems(reply: OpsReply): List<Map<String, Any?>> =
            HiveJson.asList(listResult(reply)?.get("items"))?.mapNotNull { HiveJson.asMap(it) } ?: emptyList()

        val rDefault = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        val defaultResult = listResult(rDefault)
        val defaultItems = listItems(rDefault)
        check("ops_list_default_ok", rDefault is OpsReply.Json && rDefault.op == "events.list")
        checkEq("ops_list_default_count", 20, HiveJson.asInt(defaultResult?.get("count")))
        checkEq("ops_list_default_items", 20, defaultItems.size)
        check("ops_list_desc_order", defaultItems.size == 20 &&
            defaultItems[0]["id"] == "evt-59" && defaultItems[1]["id"] == "evt-58" && defaultItems[19]["id"] == "evt-40")
        val item58 = defaultItems.getOrNull(1) ?: emptyMap()
        checkEq("ops_item_id", "evt-58", item58["id"])
        checkEq("ops_item_created", base + 58_000L, HiveJson.asLong(item58["createdAtMs"]))
        checkEq("ops_item_kind_video", "video", item58["kind"])
        checkEq("ops_item_duration", 1_580L, HiveJson.asLong(item58["durationMs"]))
        checkEq("ops_item_size", 50_058L, HiveJson.asLong(item58["sizeBytes"]))
        checkEq("ops_item_trigger", "motion", item58["trigger"])
        checkEq("ops_item_faceCount", 2, HiveJson.asInt(item58["faceCount"]))
        checkEq("ops_item_faceName", "张三", item58["faceName"])
        checkEq("ops_item_speakerName", "李四", item58["speakerName"])
        checkEq("ops_item_personCount", 3, HiveJson.asInt(item58["personCount"]))
        checkEq("ops_item_aiLabel", "有活动 62%", item58["aiLabel"])
        checkEq("ops_item_hasThumb_true", true, item58["hasThumb"])
        checkEq("ops_item_field_keys",
            setOf("id", "createdAtMs", "kind", "durationMs", "sizeBytes", "trigger",
                "faceCount", "faceName", "speakerName", "personCount", "aiLabel", "hasThumb"),
            item58.keys)
        check("ops_item_no_path_fields", item58.keys.none {
            it.equals("uri", true) || it.contains("fileName", true) || it.contains("path", true)
        })
        val item59 = defaultItems.getOrNull(0) ?: emptyMap()
        checkEq("ops_item_kind_audio", "audio", item59["kind"])
        checkEq("ops_item_hasThumb_false", false, item59["hasThumb"])
        val rawJson = HiveJson.stringify(defaultResult)
        check("ops_list_json_no_paths", !rawJson.contains("content://") && !rawJson.contains(".mp4") &&
            !rawJson.contains("fileName") && !rawJson.contains("\"uri\"") && !rawJson.contains("filePath"))
        // 轻信封 body 形状：{ok:true, op, result}
        val envBody = (rDefault as OpsReply.Json).envelopeBody()
        checkEq("ops_envelope_body_ok", true, envBody["ok"])
        checkEq("ops_envelope_body_op", "events.list", envBody["op"])
        check("ops_envelope_body_result", HiveJson.asMap(envBody["result"])?.get("items") is List<*>)
        val envelope = HiveProtocol.envelope(envBody)
        check("ops_envelope_has_proto", envelope["proto"] == HiveProtocol.PROTO &&
            envelope.containsKey("message_id") && envelope.containsKey("created_at"))

        // ---- limit 边界：1 / 50 成功；0 / -1 / 51 / 非整数 400 ----
        val rLimit1 = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("limit" to 1L))
        check("ops_limit1_ok", rLimit1 is OpsReply.Json && listItems(rLimit1).size == 1 &&
            listItems(rLimit1)[0]["id"] == "evt-59")
        val rLimit50 = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("limit" to 50L))
        val items50 = listItems(rLimit50)
        check("ops_limit50_ok", rLimit50 is OpsReply.Json && items50.size == 50 && items50[0]["id"] == "evt-59" &&
            items50[49]["id"] == "evt-10")
        checkEq("ops_limit50_count", 50, HiveJson.asInt(listResult(rLimit50)?.get("count")))
        for ((name, bad) in listOf<Pair<String, Any?>>(
            "zero" to 0L, "neg" to -1L, "over" to 51L, "string" to "x",
            "bool" to true, "double" to 1.5, "null" to null
        )) {
            val rr = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("limit" to bad))
            check("ops_bad_limit_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }

        // ---- before_ms：严格小于；缺省无；非法 400 ----
        val rBefore = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("before_ms" to base + 5_000L))
        val beforeItems = listItems(rBefore)
        check("ops_before_ms_strict_filter", rBefore is OpsReply.Json && beforeItems.size == 5 &&
            beforeItems[0]["id"] == "evt-04" && beforeItems[4]["id"] == "evt-00")
        val rBeforeEdge = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("before_ms" to base))
        check("ops_before_ms_edge_excluded", rBeforeEdge is OpsReply.Json && listItems(rBeforeEdge).isEmpty() &&
            HiveJson.asInt(listResult(rBeforeEdge)?.get("count")) == 0)
        for ((name, bad) in listOf<Pair<String, Any?>>(
            "string" to "100", "bool" to true, "double" to 100.5, "null" to null
        )) {
            val rr = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("before_ms" to bad))
            check("ops_bad_before_ms_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }

        // 未知 args 忽略；handleRequest 空 args 默认 20
        val rUnknownArgs = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("limit" to 2L, "bogus" to "x"))
        check("ops_unknown_args_ignored", rUnknownArgs is OpsReply.Json && listItems(rUnknownArgs).size == 2)
        val rBodyEmptyArgs = ops.handleRequest(
            peerA, linkedMapOf("op" to "events.list", "args" to emptyMap<String, Any?>())
        )
        check("ops_request_empty_args_default20", rBodyEmptyArgs is OpsReply.Json &&
            listItems(rBodyEmptyArgs).size == 20)

        // ---- 缺 args / args 非对象 / op 缺失或类型错 / 非法 JSON → 400 ----
        val rMissingArgs = ops.handleRequest(peerA, linkedMapOf("op" to "events.list"))
        check("ops_missing_args_400", rMissingArgs is OpsReply.Error && rMissingArgs.code == "bad_request")
        val rArgsString = ops.handleRequest(peerA, linkedMapOf("op" to "events.list", "args" to "bad"))
        check("ops_args_not_object_400", rArgsString is OpsReply.Error && rArgsString.code == "bad_request")
        val rArgsList = ops.handleRequest(peerA, linkedMapOf("op" to "events.list", "args" to listOf(1L)))
        check("ops_args_list_400", rArgsList is OpsReply.Error && rArgsList.code == "bad_request")
        val rArgsNull = ops.handleRequest(peerA, linkedMapOf("op" to "events.list", "args" to null))
        check("ops_args_null_400", rArgsNull is OpsReply.Error && rArgsNull.code == "bad_request")
        val rOpMissing = ops.handleRequest(peerA, linkedMapOf("args" to emptyMap<String, Any?>()))
        check("ops_op_missing_400", rOpMissing is OpsReply.Error && rOpMissing.code == "bad_request")
        val rOpType = ops.handleRequest(peerA, linkedMapOf("op" to 123L, "args" to emptyMap<String, Any?>()))
        check("ops_op_type_400", rOpType is OpsReply.Error && rOpType.code == "bad_request")
        val rBadJson = ops.handleBytes(peerA, "{bad".toByteArray(Charsets.UTF_8))
        check("ops_bad_json_400", rBadJson is OpsReply.Error && rBadJson.code == "bad_request")
        val rBytesEnv = ops.handleBytes(peerA, HiveJson.toBytes(HiveProtocol.envelope(
            linkedMapOf("op" to "events.list", "args" to linkedMapOf("limit" to 1L))
        )))
        check("ops_handle_bytes_envelope_ok", rBytesEnv is OpsReply.Json && listItems(rBytesEnv).size == 1)
        val rBytesBare = ops.handleBytes(
            peerA, """{"op":"events.list","args":{"limit":2}}""".toByteArray(Charsets.UTF_8)
        )
        check("ops_handle_bytes_bare_ok", rBytesBare is OpsReply.Json && listItems(rBytesBare).size == 2)

        // ---- 未知 op（如 events.nope）→ 400；仅 list+thumb 授权时 events.file → 403 ----
        for (unknownOp in listOf("events.nope", "events.delete", "unknown.op")) {
            val rr = ops.handle(peerA, unknownOp, emptyMap())
            check("ops_unknown_op_$unknownOp", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }
        val rrFileNoGrant = ops.handleRequest(
            peerA, linkedMapOf("op" to "events.file", "args" to emptyMap<String, Any?>())
        )
        check("ops_events_file_403", rrFileNoGrant is OpsReply.Error && rrFileNoGrant.code == "forbidden" &&
            rrFileNoGrant.status == 403 && rrFileNoGrant.message == "缺少授权：events.file")

        // ---- events.thumb：成功字节 / 未知 id 404 / 音频 404 / id 非法 400 ----
        val rThumbOk = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58"))
        check("ops_thumb_binary_ok", rThumbOk is OpsReply.Binary && rThumbOk.bytes.contentEquals(jpeg) &&
            rThumbOk.contentType == "image/jpeg")
        val rThumbUnknown = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "no-such-id"))
        check("ops_thumb_unknown_404", rThumbUnknown is OpsReply.Error && rThumbUnknown.code == "not_found" &&
            rThumbUnknown.status == 404 && rThumbUnknown.message == "无缩略图")
        val rThumbAudio = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-59"))
        check("ops_thumb_audio_404", rThumbAudio is OpsReply.Error && rThumbAudio.code == "not_found" &&
            rThumbAudio.status == 404)
        for ((name, bad) in listOf<Pair<String, Any?>>("missing" to null, "empty" to "", "number" to 1L)) {
            val args = if (name == "missing") emptyMap<String, Any?>() else linkedMapOf("id" to bad)
            val rr = ops.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, args)
            check("ops_thumb_bad_id_$name", rr is OpsReply.Error && rr.code == "bad_request")
        }
        // ---- 限速：list 30/60s、thumb 300/60s 分开计数；第 31/301 次 429；60 秒后恢复 ----
        var now = base
        val rateAudit = ArrayList<Map<String, Any?>>()
        val opsRate = HiveOps(
            clock = { now },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST, HiveOpsProtocol.OP_EVENTS_THUMB) },
            events = { allEvents },
            thumb = thumbFor,
            audit = { rateAudit.add(it) }
        )
        var listOk = 0
        repeat(30) {
            if (opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) is OpsReply.Json) listOk++
        }
        checkEq("ops_rate_list_first30_ok", 30, listOk)
        val rList31 = opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        check("ops_rate_list_31st_429", rList31 is OpsReply.Error && rList31.code == "rate_limited" &&
            rList31.status == 429)
        check("ops_rate_list_other_peer_ok",
            opsRate.handle(peerB, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) is OpsReply.Json)
        var thumbOk = 0
        repeat(300) {
            if (opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58")) is OpsReply.Binary) thumbOk++
        }
        checkEq("ops_rate_thumb_first300_ok_while_list_limited", 300, thumbOk)
        val rListStill = opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        check("ops_rate_list_still_429", rListStill is OpsReply.Error && rListStill.code == "rate_limited")
        val rThumb301 = opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58"))
        check("ops_rate_thumb_301st_429", rThumb301 is OpsReply.Error && rThumb301.code == "rate_limited" &&
            rThumb301.status == 429)
        checkEq("ops_rate_list_audit_429", 2, rateAudit.count {
            it["peer_node_id"] == peerA && it["op"] == "events.list" && it["ok"] == false && it["error"] == "rate_limited"
        })
        checkEq("ops_rate_thumb_audit_429", 1, rateAudit.count {
            it["peer_node_id"] == peerA && it["op"] == "events.thumb" && it["ok"] == false && it["error"] == "rate_limited"
        })
        now += 60_000L
        check("ops_rate_list_recovered_60s",
            opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) is OpsReply.Json)
        check("ops_rate_thumb_recovered_60s",
            opsRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58")) is OpsReply.Binary)

        // ---- 审计：每次调用一条（含 403/400/404），字段为 event/peer_node_id/op/ok/error?/count? ----
        val auditOnly = ArrayList<Map<String, Any?>>()
        var allowOps = false
        val opsAudit = HiveOps(
            clock = { base },
            trustOps = {
                if (allowOps) listOf(HiveOpsProtocol.OP_EVENTS_LIST, HiveOpsProtocol.OP_EVENTS_THUMB) else emptyList()
            },
            events = { allEvents.take(3) },
            thumb = { null },
            audit = { auditOnly.add(it) }
        )
        val a1 = opsAudit.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        allowOps = true
        val a2 = opsAudit.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap())
        val a3 = opsAudit.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, linkedMapOf("limit" to 99L))
        val a4 = opsAudit.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-00"))
        val a5 = opsAudit.handle(peerA, "events.nope", emptyMap())
        val a6 = opsAudit.handleBytes(peerA, "{broken".toByteArray(Charsets.UTF_8))
        check("ops_audit_calls", a1 is OpsReply.Error && a2 is OpsReply.Json && a3 is OpsReply.Error &&
            a4 is OpsReply.Error && a5 is OpsReply.Error && a6 is OpsReply.Error)
        checkEq("ops_audit_one_per_call", 6, auditOnly.size)
        check("ops_audit_all_base_fields", auditOnly.all {
            it["event"] == "ops" && it["peer_node_id"] == peerA && it.containsKey("op") && it.containsKey("ok")
        })
        checkEq("ops_audit_403_fields", listOf("events.list", false, "forbidden"),
            listOf(auditOnly[0]["op"], auditOnly[0]["ok"], auditOnly[0]["error"]))
        check("ops_audit_403_no_count", !auditOnly[0].containsKey("count"))
        checkEq("ops_audit_ok_fields", listOf("events.list", true, 3L),
            listOf(auditOnly[1]["op"], auditOnly[1]["ok"], HiveJson.asLong(auditOnly[1]["count"])))
        check("ops_audit_ok_no_error", !auditOnly[1].containsKey("error"))
        checkEq("ops_audit_400_fields", listOf("events.list", false, "bad_request"),
            listOf(auditOnly[2]["op"], auditOnly[2]["ok"], auditOnly[2]["error"]))
        checkEq("ops_audit_404_fields", listOf("events.thumb", false, "not_found"),
            listOf(auditOnly[3]["op"], auditOnly[3]["ok"], auditOnly[3]["error"]))
        checkEq("ops_audit_unknown_op_fields", listOf("events.nope", false, "bad_request"),
            listOf(auditOnly[4]["op"], auditOnly[4]["ok"], auditOnly[4]["error"]))

        // ---- events.file：协议常量 / 单开可通 / 403 顺序 / 参数 / clamp / 大小 / 404 / 500 / 限速 / 审计 ----
        check("ops_supported_has_file", HiveOpsProtocol.OP_EVENTS_FILE in HiveOpsProtocol.SUPPORTED_OPS &&
            HiveOpsProtocol.SUPPORTED_OPS.size == 6 &&
            HiveOpsProtocol.OP_MIC_CHUNK in HiveOpsProtocol.SUPPORTED_OPS &&
            HiveOpsProtocol.OP_CAMERA_SNAPSHOT in HiveOpsProtocol.SUPPORTED_OPS &&
            HiveOpsProtocol.OP_SCREEN_SHOW in HiveOpsProtocol.SUPPORTED_OPS)
        checkEq("ops_file_max_bytes", 209_715_200L, HiveOpsProtocol.FILE_MAX_BYTES)
        checkEq("ops_file_chunk_max", 4_194_304, HiveOpsProtocol.FILE_CHUNK_MAX)
        checkEq("ops_file_chunk_default", 4_194_304, HiveOpsProtocol.FILE_CHUNK_DEFAULT)
        checkEq("ops_file_rate_limit", 120, HiveOpsProtocol.FILE_RATE_LIMIT)
        checkEq("ops_file_ct_video", "video/mp4", HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO)
        checkEq("ops_file_ct_audio", "audio/mp4", HiveOpsProtocol.FILE_CONTENT_TYPE_AUDIO)

        val fileBytes = ByteArray(10) { (0x41 + it).toByte() }
        val videoInfo = FileInfo(10L, HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO)
        val audioInfo = FileInfo(20L, HiveOpsProtocol.FILE_CONTENT_TYPE_AUDIO)
        val bigInfo = FileInfo(6_000_000L, HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO)
        val overInfo = FileInfo(HiveOpsProtocol.FILE_MAX_BYTES + 1L, HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO)
        var lastFileOffset = -1L
        var lastFileLength = -1
        val fileInfoFn: (String) -> FileInfo? = { id ->
            when (id) {
                "evt-file" -> videoInfo
                "evt-audio-file" -> audioInfo
                "evt-big" -> bigInfo
                "evt-over" -> overInfo
                "evt-null-read" -> videoInfo
                "evt-empty-read" -> videoInfo
                else -> null
            }
        }
        val fileReadFn: (String, Long, Int) -> ByteArray? = { id, off, len ->
            lastFileOffset = off
            lastFileLength = len
            when (id) {
                "evt-file" -> {
                    if (off >= fileBytes.size) ByteArray(0)
                    else {
                        val start = off.toInt()
                        val end = minOf(fileBytes.size, start + len)
                        fileBytes.copyOfRange(start, end)
                    }
                }
                "evt-audio-file", "evt-big" -> ByteArray(minOf(len, 8)) { 0x55 }
                "evt-null-read" -> null
                "evt-empty-read" -> ByteArray(0)
                else -> null
            }
        }
        val auditFile = ArrayList<Map<String, Any?>>()
        val opsFile = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST, HiveOpsProtocol.OP_EVENTS_THUMB, HiveOpsProtocol.OP_EVENTS_FILE) },
            events = { allEvents },
            thumb = thumbFor,
            audit = { auditFile.add(it) },
            fileInfo = fileInfoFn,
            fileRead = fileReadFn
        )
        val rFileOk = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file"))
        val bFileOk = rFileOk as? OpsReply.Binary
        check("ops_file_ok_binary", bFileOk != null && bFileOk.bytes.contentEquals(fileBytes) &&
            bFileOk.contentType == HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO)
        checkEq("ops_file_headers_size", "10", bFileOk?.headers?.get("X-File-Size"))
        checkEq("ops_file_headers_offset", "0", bFileOk?.headers?.get("X-Offset"))
        checkEq("ops_file_headers_length", "10", bFileOk?.headers?.get("X-Length"))
        checkEq("ops_file_clamped_read_len", 10, lastFileLength)
        val rFileAudio = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-audio-file"))
        check("ops_file_audio_content_type", rFileAudio is OpsReply.Binary &&
            rFileAudio.contentType == HiveOpsProtocol.FILE_CONTENT_TYPE_AUDIO)

        val opsFileOnly = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_FILE) },
            events = { allEvents },
            thumb = thumbFor,
            fileInfo = fileInfoFn,
            fileRead = fileReadFn
        )
        check("ops_file_only_grant_ok",
            opsFileOnly.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file")) is OpsReply.Binary)
        check("ops_file_only_list_403",
            (opsFileOnly.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) as? OpsReply.Error)?.code == "forbidden")
        check("ops_file_only_thumb_403",
            (opsFileOnly.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58")) as? OpsReply.Error)?.code == "forbidden")
        val rFileNoAuth = opsNoAuth.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file"))
        check("ops_file_noauth_403_msg", rFileNoAuth is OpsReply.Error && rFileNoAuth.code == "forbidden" &&
            rFileNoAuth.status == 403 && rFileNoAuth.message == "缺少授权：events.file")
        val rFileNoArgsNoAuth = opsNoAuth.handleRequest(peerA, linkedMapOf("op" to "events.file"))
        check("ops_file_args_check_before_auth", rFileNoArgsNoAuth is OpsReply.Error &&
            rFileNoArgsNoAuth.code == "bad_request")

        for ((name, args) in listOf<Pair<String, Map<String, Any?>>>(
            "missing" to emptyMap<String, Any?>(),
            "empty" to linkedMapOf("id" to ""),
            "number" to linkedMapOf("id" to 1L),
            "null" to linkedMapOf("id" to null)
        )) {
            val rr = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, args)
            check("ops_file_bad_id_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }
        for ((name, bad) in listOf<Pair<String, Any?>>(
            "bool" to true, "float" to 1.5, "string" to "1", "neg" to -1L, "null" to null
        )) {
            val rr = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
                linkedMapOf("id" to "evt-file", "offset" to bad))
            check("ops_file_bad_offset_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }
        for ((name, bad) in listOf<Pair<String, Any?>>(
            "zero" to 0L, "over" to 4_194_305L, "float" to 1.5, "bool" to true, "string" to "1", "neg" to -1L
        )) {
            val rr = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
                linkedMapOf("id" to "evt-file", "length" to bad))
            check("ops_file_bad_length_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }

        val rBigDefault = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-big"))
        val bBigDefault = rBigDefault as? OpsReply.Binary
        check("ops_file_default_len_requested", bBigDefault != null && lastFileOffset == 0L &&
            lastFileLength == HiveOpsProtocol.FILE_CHUNK_DEFAULT)
        check("ops_file_default_headers", bBigDefault?.headers?.get("X-File-Size") == "6000000" &&
            bBigDefault.headers["X-Offset"] == "0" && bBigDefault.headers["X-Length"] == "8")
        val rLen1 = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
            linkedMapOf("id" to "evt-big", "length" to 1L))
        check("ops_file_len1_ok", rLen1 is OpsReply.Binary && rLen1.bytes.size == 1 && lastFileLength == 1)
        val rFileUnknownArgs = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
            linkedMapOf("id" to "evt-file", "bogus" to "ignored"))
        check("ops_file_unknown_args_ignored", rFileUnknownArgs is OpsReply.Binary)
        val rClamp = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
            linkedMapOf("id" to "evt-file", "offset" to 7L, "length" to 100L))
        val bClamp = rClamp as? OpsReply.Binary
        check("ops_file_clamp_tail_bytes", bClamp != null && bClamp.bytes.contentEquals(fileBytes.copyOfRange(7, 10)) &&
            lastFileOffset == 7L && lastFileLength == 3)
        check("ops_file_clamp_headers", bClamp?.headers?.get("X-File-Size") == "10" &&
            bClamp.headers["X-Offset"] == "7" && bClamp.headers["X-Length"] == "3")

        for ((name, off) in listOf<Pair<String, Long>>("eq" to 10L, "gt" to 11L)) {
            val rr = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE,
                linkedMapOf("id" to "evt-file", "offset" to off))
            check("ops_file_offset_$name", rr is OpsReply.Error && rr.code == "bad_request" &&
                rr.status == 400 && rr.message == "offset 超出文件大小")
        }
        val rOver = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-over"))
        check("ops_file_over_200mb", rOver is OpsReply.Error && rOver.code == "bad_request" && rOver.status == 400 &&
            rOver.message == "文件超过 200 MB 上限")
        val rNoFile = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-nope"))
        check("ops_file_not_found", rNoFile is OpsReply.Error && rNoFile.code == "not_found" &&
            rNoFile.status == 404 && rNoFile.message == "无对应事件文件")
        val rNullRead = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-null-read"))
        check("ops_file_read_null_500", rNullRead is OpsReply.Error && rNullRead.code == "internal" &&
            rNullRead.status == 500 && rNullRead.message == "读取文件失败")
        val rEmptyRead = opsFile.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-empty-read"))
        check("ops_file_read_empty_500", rEmptyRead is OpsReply.Error && rEmptyRead.code == "internal" &&
            rEmptyRead.status == 500)

        val fileAudits = auditFile.filter { it["op"] == HiveOpsProtocol.OP_EVENTS_FILE }
        check("ops_file_audit_one_per_call", fileAudits.size == auditFile.size)
        check("ops_file_audit_success_count", fileAudits.any {
            it["ok"] == true && it["count"] == 10 && !it.containsKey("error")
        })
        check("ops_file_audit_success_big", fileAudits.any {
            it["ok"] == true && it["count"] == 8 && it["event"] == "ops" && it["peer_node_id"] == peerA
        })
        check("ops_file_audit_not_found", fileAudits.any {
            it["ok"] == false && it["error"] == "not_found" && !it.containsKey("count")
        })
        check("ops_file_audit_internal", fileAudits.any {
            it["ok"] == false && it["error"] == "internal" && !it.containsKey("count")
        })
        check("ops_file_audit_bad_request", fileAudits.any {
            it["ok"] == false && it["error"] == "bad_request" && !it.containsKey("count")
        })

        var fileNow = base
        val auditFileRate = ArrayList<Map<String, Any?>>()
        val opsFileRate = HiveOps(
            clock = { fileNow },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST, HiveOpsProtocol.OP_EVENTS_THUMB, HiveOpsProtocol.OP_EVENTS_FILE) },
            events = { allEvents },
            thumb = thumbFor,
            audit = { auditFileRate.add(it) },
            fileInfo = { FileInfo(100L, HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO) },
            fileRead = { _, _, len -> ByteArray(minOf(len, 2)) { 0x7A } }
        )
        var fileOkCount = 0
        repeat(120) {
            if (opsFileRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file")) is OpsReply.Binary) {
                fileOkCount++
            }
        }
        checkEq("ops_file_rate_first120_ok", 120, fileOkCount)
        val rFile121 = opsFileRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file"))
        check("ops_file_rate_121st_429", rFile121 is OpsReply.Error && rFile121.code == "rate_limited" &&
            rFile121.status == 429)
        check("ops_file_rate_list_independent",
            opsFileRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) is OpsReply.Json)
        check("ops_file_rate_thumb_independent",
            opsFileRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_THUMB, linkedMapOf("id" to "evt-58")) is OpsReply.Binary)
        checkEq("ops_file_rate_429_audited", 1, auditFileRate.count {
            it["op"] == "events.file" && it["ok"] == false && it["error"] == "rate_limited"
        })
        fileNow += 60_000L
        check("ops_file_rate_recovered_60s",
            opsFileRate.handle(peerA, HiveOpsProtocol.OP_EVENTS_FILE, linkedMapOf("id" to "evt-file")) is OpsReply.Binary)
        // ---- v2.13 媒体 op：mic.chunk / camera.snapshot（协议常量 / 200 二进制 / 头 / 边界 / 403 / 503 / 限速 / 审计节流） ----
        checkEq("ops_mic_rate_limit_const", 600, HiveOpsProtocol.MIC_RATE_LIMIT)
        checkEq("ops_camera_rate_limit_const", 600, HiveOpsProtocol.CAMERA_RATE_LIMIT)
        checkEq("ops_mic_ms_default_const", 400, HiveOpsProtocol.MIC_MS_DEFAULT)
        checkEq("ops_mic_ct_const", "application/octet-stream", HiveOpsProtocol.MIC_CONTENT_TYPE)
        checkEq("ops_mic_audio_header_const", "X-Audio-Format", HiveOpsProtocol.MIC_AUDIO_HEADER_NAME)
        checkEq("ops_mic_audio_header_val_const", "pcm-s16le-16000-mono", HiveOpsProtocol.MIC_AUDIO_HEADER_VALUE)
        checkEq("ops_camera_ct_const", "image/jpeg", HiveOpsProtocol.CAMERA_CONTENT_TYPE)

        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x10, 0x20, 0x30, 0xFF.toByte(), 0xD9.toByte()
        )
        fun fakePcm(ms: Int): ByteArray =
            ByteArray(2 * 16_000 * ms / 1000) { i -> ((i * 7 + 3) and 0xFF).toByte() }
        var mediaMicCalls = 0
        var lastMicMs = -1
        var micFail: HiveMediaResult.Fail? = null
        var camFail: HiveMediaResult.Fail? = null
        val fakeMedia = object : HiveMediaProvider {
            override fun micChunk(ms: Int): HiveMediaResult {
                mediaMicCalls++
                lastMicMs = ms
                micFail?.let { return it }
                return HiveMediaResult.Bytes(fakePcm(ms))
            }
            override fun cameraJpeg(): HiveMediaResult {
                camFail?.let { return it }
                return HiveMediaResult.Bytes(fakeJpeg)
            }
        }
        var mediaNow = base
        val mediaAudits = ArrayList<Map<String, Any?>>()
        val mediaOps = HiveOps(
            clock = { mediaNow },
            trustOps = { listOf(HiveOpsProtocol.OP_MIC_CHUNK, HiveOpsProtocol.OP_CAMERA_SNAPSHOT) },
            audit = { mediaAudits.add(it) },
            media = fakeMedia
        )
        // mic.chunk 缺省 ms=400 → 12800 字节 + Content-Type + X-Audio-Format
        val rMicDefault = mediaOps.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        val micBin = rMicDefault as? OpsReply.Binary
        check("ops_mic_default_12800", micBin != null && micBin.bytes.size == 12_800 && micBin.bytes.contentEquals(fakePcm(400)))
        checkEq("ops_mic_default_ms", 400, lastMicMs)
        checkEq("ops_mic_content_type", "application/octet-stream", micBin?.contentType)
        checkEq("ops_mic_audio_header", "pcm-s16le-16000-mono", micBin?.headers?.get("X-Audio-Format"))
        checkEq("ops_mic_audio_header_all", mapOf("X-Audio-Format" to "pcm-s16le-16000-mono"), micBin?.headers)
        // 线缆层：HiveHttpCodec 保留 X-Audio-Format 且 Content-Length=12800
        val micOut = ByteArrayOutputStream()
        if (micBin != null) {
            HiveHttpCodec.writeResponse(micOut, 200, micBin.bytes, false, contentType = micBin.contentType, extraHeaders = micBin.headers)
        }
        val micResp = HiveHttpCodec.readResponse(ByteArrayInputStream(micOut.toByteArray()))
        checkEq("ops_mic_http_audio_header_wire", "pcm-s16le-16000-mono", micResp.headers["x-audio-format"])
        checkEq("ops_mic_http_content_type", "application/octet-stream", micResp.headers["content-type"])
        checkEq("ops_mic_http_content_length", "12800", micResp.headers["content-length"])
        check("ops_mic_http_body_exact", micResp.body.contentEquals(fakePcm(400)))
        // ms 边界：100 → 3200、1000 → 32000
        val rMicMin = mediaOps.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L))
        check("ops_mic_min_3200", rMicMin is OpsReply.Binary && rMicMin.bytes.size == 3_200)
        val rMicMax = mediaOps.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 1_000L))
        check("ops_mic_max_32000", rMicMax is OpsReply.Binary && rMicMax.bytes.size == 32_000)
        // ms 非法（0/99/1001/"400"/true/浮点/null）→ 400，且不调用 provider
        val micCallsBeforeBad = mediaMicCalls
        for ((name, bad) in listOf<Pair<String, Any?>>(
            "zero" to 0L,
            "below" to 99L,
            "above" to 1001L,
            "string" to "400",
            "bool" to true,
            "float" to 400.5,
            "null" to null
        )) {
            val rr = mediaOps.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to bad))
            check("ops_mic_bad_ms_$name", rr is OpsReply.Error && rr.code == "bad_request" && rr.status == 400)
        }
        checkEq("ops_mic_bad_ms_no_provider", micCallsBeforeBad, mediaMicCalls)
        // camera.snapshot：200 image/jpeg 原始 JPEG，args 忽略，无 X-Audio-Format
        val rCam = mediaOps.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        val camBin = rCam as? OpsReply.Binary
        check("ops_camera_binary_ok", camBin != null && camBin.bytes.contentEquals(fakeJpeg) && camBin.contentType == "image/jpeg")
        check("ops_camera_no_extra_headers", camBin?.headers?.isEmpty() == true)
        check("ops_camera_jpeg_magic", camBin != null && camBin.bytes.size >= 2 &&
            (camBin.bytes[0].toInt() and 0xFF) == 0xFF && (camBin.bytes[1].toInt() and 0xFF) == 0xD8)
        val rCamArgs = mediaOps.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, linkedMapOf("foo" to "bar", "ms" to 999L))
        check("ops_camera_args_ignored", rCamArgs is OpsReply.Binary && rCamArgs.bytes.contentEquals(fakeJpeg))
        // 未授权 403 文案照旧
        val opsMediaNoAuth = HiveOps(
            clock = { base },
            trustOps = { emptyList() },
            audit = {},
            media = fakeMedia
        )
        val rMicNoAuth = opsMediaNoAuth.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        check("ops_mic_unauth_403", rMicNoAuth is OpsReply.Error && rMicNoAuth.status == 403 &&
            rMicNoAuth.code == "forbidden" && rMicNoAuth.message == "缺少授权：mic.chunk")
        val rCamNoAuth = opsMediaNoAuth.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        check("ops_camera_unauth_403", rCamNoAuth is OpsReply.Error && rCamNoAuth.status == 403 &&
            rCamNoAuth.code == "forbidden" && rCamNoAuth.message == "缺少授权：camera.snapshot")
        // provider 失败 → 503 unavailable 中文原因（retryable=true）
        micFail = HiveMediaResult.Fail("未授予麦克风权限", retryable = true)
        val rMicFail = mediaOps.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        check("ops_mic_provider_fail_503", rMicFail is OpsReply.Error && rMicFail.code == "unavailable" &&
            rMicFail.status == 503 && rMicFail.retryable && rMicFail.message == "未授予麦克风权限")
        micFail = null
        camFail = HiveMediaResult.Fail("手机上请先在设置里打开「USB 外接」开关（不用插线）", retryable = true)
        val rCamFail = mediaOps.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        check("ops_camera_provider_fail_503", rCamFail is OpsReply.Error && rCamFail.code == "unavailable" &&
            rCamFail.status == 503 && rCamFail.retryable &&
            rCamFail.message == "手机上请先在设置里打开「USB 外接」开关（不用插线）")
        camFail = null
        // 未注入 media（旧调用/自测默认）→ 503「手机端不支持（请升级 MU）」
        val opsNoMedia = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_MIC_CHUNK, HiveOpsProtocol.OP_CAMERA_SNAPSHOT) },
            audit = {}
        )
        val rNoMediaMic = opsNoMedia.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        check("ops_mic_no_media_503", rNoMediaMic is OpsReply.Error && rNoMediaMic.code == "unavailable" &&
            rNoMediaMic.status == 503 && !rNoMediaMic.retryable && rNoMediaMic.message == "手机端不支持（请升级 MU）")
        val rNoMediaCam = opsNoMedia.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        check("ops_camera_no_media_503", rNoMediaCam is OpsReply.Error && rNoMediaCam.code == "unavailable" &&
            rNoMediaCam.status == 503 && !rNoMediaCam.retryable && rNoMediaCam.message == "手机端不支持（请升级 MU）")
        // 未知 op 仍 400
        val rUnknownOp = mediaOps.handle(peerA, "events.nope", emptyMap())
        check("ops_media_unknown_op_400", rUnknownOp is OpsReply.Error && rUnknownOp.code == "bad_request" && rUnknownOp.status == 400)
        // 两个媒体 op 各自 600/60s 独立限速
        var rateMediaNow = base
        val rateMediaAudits = ArrayList<Map<String, Any?>>()
        val opsMediaRate = HiveOps(
            clock = { rateMediaNow },
            trustOps = { listOf(HiveOpsProtocol.OP_MIC_CHUNK, HiveOpsProtocol.OP_CAMERA_SNAPSHOT) },
            audit = { rateMediaAudits.add(it) },
            media = fakeMedia
        )
        var mediaMicOk = 0
        repeat(600) {
            if (opsMediaRate.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L)) is OpsReply.Binary) mediaMicOk++
        }
        checkEq("ops_mic_rate_first600_ok", 600, mediaMicOk)
        val rMic601 = opsMediaRate.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L))
        check("ops_mic_rate_601st_429", rMic601 is OpsReply.Error && rMic601.code == "rate_limited" && rMic601.status == 429)
        val rCamWhileMicLimited = opsMediaRate.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        check("ops_camera_rate_independent_while_mic_limited", rCamWhileMicLimited is OpsReply.Binary)
        var mediaCamOk = 1
        repeat(599) {
            if (opsMediaRate.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap()) is OpsReply.Binary) mediaCamOk++
        }
        checkEq("ops_camera_rate_first600_ok", 600, mediaCamOk)
        val rCam601 = opsMediaRate.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        check("ops_camera_rate_601st_429", rCam601 is OpsReply.Error && rCam601.code == "rate_limited" && rCam601.status == 429)
        rateMediaNow += 60_000L
        check("ops_mic_rate_recovered_60s",
            opsMediaRate.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L)) is OpsReply.Binary)
        check("ops_camera_rate_recovered_60s",
            opsMediaRate.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap()) is OpsReply.Binary)
        // 审计节流：成功 60s 1 条；失败按 (code) 10s 1 条；其它 op 每次一条
        var throttleNow = base
        val throttleAudits = ArrayList<Map<String, Any?>>()
        val opsMediaThrottle = HiveOps(
            clock = { throttleNow },
            trustOps = { listOf(HiveOpsProtocol.OP_MIC_CHUNK, HiveOpsProtocol.OP_CAMERA_SNAPSHOT) },
            audit = { throttleAudits.add(it) },
            media = fakeMedia
        )
        repeat(20) { opsMediaThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L)) }
        val micSuccessAudits = throttleAudits.filter { it["op"] == "mic.chunk" && it["ok"] == true }
        checkEq("ops_mic_audit_throttle_20_to_1", 1, micSuccessAudits.size)
        checkEq("ops_mic_audit_success_count_bytes", 3_200L, HiveJson.asLong(micSuccessAudits.firstOrNull()?.get("count")))
        throttleNow += 59_999L
        opsMediaThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L))
        checkEq("ops_mic_audit_still_1_before_60s",
            1, throttleAudits.count { it["op"] == "mic.chunk" && it["ok"] == true })
        throttleNow += 1L
        opsMediaThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, linkedMapOf("ms" to 100L))
        checkEq("ops_mic_audit_2nd_after_60s",
            2, throttleAudits.count { it["op"] == "mic.chunk" && it["ok"] == true })
        opsMediaThrottle.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        opsMediaThrottle.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap())
        val camSuccessAudits = throttleAudits.filter { it["op"] == "camera.snapshot" && it["ok"] == true }
        checkEq("ops_camera_audit_throttle_2_to_1", 1, camSuccessAudits.size)
        checkEq("ops_camera_audit_success_count_bytes", fakeJpeg.size.toLong(), HiveJson.asLong(camSuccessAudits.firstOrNull()?.get("count")))

        var failNow = base
        val failAudits = ArrayList<Map<String, Any?>>()
        val opsMediaFailThrottle = HiveOps(
            clock = { failNow },
            trustOps = { emptyList() },
            audit = { failAudits.add(it) }
        )
        repeat(5) { opsMediaFailThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap()) }
        checkEq("ops_mic_audit_fail_throttle_5_to_1",
            1, failAudits.count { it["op"] == "mic.chunk" && it["ok"] == false && it["error"] == "forbidden" })
        failNow += 9_999L
        opsMediaFailThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        checkEq("ops_mic_audit_fail_still_1_before_10s",
            1, failAudits.count { it["op"] == "mic.chunk" && it["ok"] == false && it["error"] == "forbidden" })
        failNow += 1L
        opsMediaFailThrottle.handle(peerA, HiveOpsProtocol.OP_MIC_CHUNK, emptyMap())
        checkEq("ops_mic_audit_fail_2nd_after_10s",
            2, failAudits.count { it["op"] == "mic.chunk" && it["ok"] == false && it["error"] == "forbidden" })
        // 其它 op 不受节流影响：events.list 连打 5 次 = 5 条审计
        val nonMediaAudits = ArrayList<Map<String, Any?>>()
        val opsNonMedia = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_EVENTS_LIST) },
            events = { allEvents.take(1) },
            audit = { nonMediaAudits.add(it) }
        )
        repeat(5) { opsNonMedia.handle(peerA, HiveOpsProtocol.OP_EVENTS_LIST, emptyMap()) }
        checkEq("ops_non_media_audit_every_call", 5, nonMediaAudits.size)

        // ---- v2.14 screen.show（协议常量 / 参数边界 / 未开页面 / 成功 / 限速 / 审计 / ScreenBoardCore 状态机） ----
        checkEq("ops_screen_supported_list", listOf(
            "events.list", "events.thumb", "events.file", "mic.chunk", "camera.snapshot", "screen.show"
        ), HiveOpsProtocol.SUPPORTED_OPS)
        checkEq("ops_screen_rate_limit_const", 30, HiveOpsProtocol.SCREEN_RATE_LIMIT)
        checkEq("ops_screen_text_max_const", 200, HiveOpsProtocol.SCREEN_TEXT_MAX_CHARS)
        checkEq("ops_screen_duration_default_const", 30_000L, HiveOpsProtocol.SCREEN_DURATION_DEFAULT_MS)
        checkEq("ops_screen_duration_min_const", 1_000L, HiveOpsProtocol.SCREEN_DURATION_MIN_MS)
        checkEq("ops_screen_duration_max_const", 600_000L, HiveOpsProtocol.SCREEN_DURATION_MAX_MS)

        var screenCalls = 0
        var lastScreenText: String? = null
        var lastScreenDuration = -1L
        var screenFail: ScreenShowResult.Fail? = null
        var screenThrow = false
        val fakeScreen = object : HiveScreenProvider {
            override fun show(text: String, durationMs: Long): ScreenShowResult {
                screenCalls++
                lastScreenText = text
                lastScreenDuration = durationMs
                if (screenThrow) throw IllegalStateException("boom")
                screenFail?.let { return it }
                return ScreenShowResult.Shown(durationMs)
            }
        }
        var screenNow = base
        val screenAudits = ArrayList<Map<String, Any?>>()
        val screenOps = HiveOps(
            clock = { screenNow },
            trustOps = { listOf(HiveOpsProtocol.OP_SCREEN_SHOW) },
            audit = { screenAudits.add(it) },
            screen = fakeScreen
        )
        // (b) 默认时长 30000、trim 后传给 provider、成功 JSON 轻信封
        val rScreenDefault = screenOps.handle(
            peerA,
            HiveOpsProtocol.OP_SCREEN_SHOW,
            linkedMapOf("text" to "  水开了！关火  ")
        )
        val screenJson = rScreenDefault as? OpsReply.Json
        check("ops_screen_default_json", screenJson != null &&
            screenJson.op == "screen.show" &&
            screenJson.result["shown"] == true &&
            HiveJson.asLong(screenJson.result["duration_ms"]) == 30_000L)
        checkEq("ops_screen_provider_trimmed_text", "水开了！关火", lastScreenText)
        checkEq("ops_screen_provider_default_ms", 30_000L, lastScreenDuration)
        val screenEnvelope = screenJson?.envelopeBody()
        check("ops_screen_envelope_body", screenEnvelope?.get("ok") == true &&
            screenEnvelope["op"] == "screen.show" &&
            HiveJson.asMap(screenEnvelope?.get("result"))?.get("shown") == true)
        checkEq("ops_screen_audit_success", 1, screenAudits.count { it["op"] == "screen.show" && it["ok"] == true })
        check("ops_screen_audit_no_count", screenAudits.none { it["op"] == "screen.show" && it.containsKey("count") })

        // (c) text 边界：空/空白/非字符串/201 字 → 400；200 个 emoji（UTF-16 400、码点 200）→ 成功
        val screenCallsBeforeBadText = screenCalls
        for ((name, badText) in listOf<Pair<String, Any?>>(
            "empty" to "",
            "spaces" to "   ",
            "non_string" to 123L,
            "null" to null,
            "over_200" to "字".repeat(201),
            "list" to listOf("x")
        )) {
            val rr = screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to badText))
            check("ops_screen_bad_text_$name", rr is OpsReply.Error && rr.code == "bad_request" &&
                rr.status == 400 && rr.message == "text 必须是 1..200 个字符的字符串（去掉首尾空白）")
        }
        val rScreenNoText = screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, emptyMap())
        check("ops_screen_bad_text_missing", rScreenNoText is OpsReply.Error &&
            rScreenNoText.code == "bad_request" && rScreenNoText.status == 400)
        checkEq("ops_screen_bad_text_no_provider", screenCallsBeforeBadText, screenCalls)
        val emoji200 = "😀".repeat(200)
        checkEq("ops_screen_emoji_utf16_len", 400, emoji200.length)
        val rEmoji = screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to emoji200))
        val emojiJson = rEmoji as? OpsReply.Json
        check("ops_screen_emoji_200_ok", emojiJson != null &&
            emojiJson.result["shown"] == true &&
            HiveJson.asLong(emojiJson.result["duration_ms"]) == 30_000L)
        checkEq("ops_screen_emoji_passed_text", emoji200, lastScreenText)
        screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to " 你好 "))
        checkEq("ops_screen_trim_cn", "你好", lastScreenText)

        // (d) duration_ms：999/600001/"30000"/true/300.5/null → 400；1000 与 600000 → 成功
        val screenCallsBeforeBadDur = screenCalls
        for ((name, badDur) in listOf<Pair<String, Any?>>(
            "below" to 999L,
            "above" to 600_001L,
            "string" to "30000",
            "bool" to true,
            "float" to 300.5,
            "null" to null
        )) {
            val rr = screenOps.handle(
                peerA,
                HiveOpsProtocol.OP_SCREEN_SHOW,
                linkedMapOf("text" to "你好", "duration_ms" to badDur)
            )
            check("ops_screen_bad_duration_$name", rr is OpsReply.Error && rr.code == "bad_request" &&
                rr.status == 400 && rr.message == "duration_ms 必须是 1000..600000 的整数")
        }
        checkEq("ops_screen_bad_duration_no_provider", screenCallsBeforeBadDur, screenCalls)
        val rDurMin = screenOps.handle(
            peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "最小", "duration_ms" to 1_000L)
        )
        check("ops_screen_duration_min_ok", rDurMin is OpsReply.Json && lastScreenDuration == 1_000L)
        val rDurMax = screenOps.handle(
            peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "最大", "duration_ms" to 600_000L)
        )
        check("ops_screen_duration_max_ok", rDurMax is OpsReply.Json && lastScreenDuration == 600_000L)
        val rScreenUnknownArgs = screenOps.handle(
            peerA,
            HiveOpsProtocol.OP_SCREEN_SHOW,
            linkedMapOf("text" to "未知参数", "foo" to "bar", "duration_ms" to 5_000L)
        )
        check("ops_screen_unknown_args_ignored", rScreenUnknownArgs is OpsReply.Json && lastScreenDuration == 5_000L)

        // (e) 页面没开 / 无 provider / provider 异常 / 未授权
        screenFail = ScreenShowResult.Fail("unavailable", "手机未打开提示屏页面", retryable = true)
        val rScreenClosed = screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "你好"))
        check("ops_screen_not_open_503", rScreenClosed is OpsReply.Error &&
            rScreenClosed.code == "unavailable" && rScreenClosed.status == 503 &&
            rScreenClosed.retryable && rScreenClosed.message == "手机未打开提示屏页面")
        screenFail = null
        screenThrow = true
        val rScreenThrow = screenOps.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "你好"))
        check("ops_screen_provider_throw_503", rScreenThrow is OpsReply.Error &&
            rScreenThrow.code == "unavailable" && rScreenThrow.status == 503 &&
            rScreenThrow.retryable && rScreenThrow.message == "显示提示失败")
        screenThrow = false
        val opsNoScreen = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_SCREEN_SHOW) },
            audit = {}
        )
        val rNoScreen = opsNoScreen.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "你好"))
        check("ops_screen_no_provider_503", rNoScreen is OpsReply.Error &&
            rNoScreen.code == "unavailable" && rNoScreen.status == 503 &&
            !rNoScreen.retryable && rNoScreen.message == "手机端不支持（请升级 MU）")
        val screenNoAuthAudits = ArrayList<Map<String, Any?>>()
        val opsScreenNoAuth = HiveOps(
            clock = { base },
            trustOps = { emptyList() },
            audit = { screenNoAuthAudits.add(it) },
            screen = fakeScreen
        )
        val rScreenNoAuth = opsScreenNoAuth.handle(
            peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "你好")
        )
        check("ops_screen_unauth_403", rScreenNoAuth is OpsReply.Error &&
            rScreenNoAuth.code == "forbidden" && rScreenNoAuth.status == 403 &&
            rScreenNoAuth.message == "缺少授权：screen.show")

        // (f) 限速 30/60s、第 31 次 429、+60s 恢复、与 camera 互不影响
        var screenRateNow = base
        val opsScreenRate = HiveOps(
            clock = { screenRateNow },
            trustOps = { listOf(HiveOpsProtocol.OP_SCREEN_SHOW, HiveOpsProtocol.OP_CAMERA_SNAPSHOT) },
            audit = {},
            media = fakeMedia,
            screen = fakeScreen
        )
        var screenRateOk = 0
        repeat(30) {
            if (opsScreenRate.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "限速"))
                is OpsReply.Json) screenRateOk++
        }
        checkEq("ops_screen_rate_first30_ok", 30, screenRateOk)
        val rScreen31st = opsScreenRate.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "限速"))
        check("ops_screen_rate_31st_429", rScreen31st is OpsReply.Error &&
            rScreen31st.code == "rate_limited" && rScreen31st.status == 429 &&
            rScreen31st.message == "请求过于频繁，请稍后再试")
        check("ops_screen_rate_camera_independent",
            opsScreenRate.handle(peerA, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, emptyMap()) is OpsReply.Binary)
        screenRateNow += 60_000L
        check("ops_screen_rate_recovered_60s",
            opsScreenRate.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "限速")) is OpsReply.Json)

        // (g) 审计逐次一条（不进媒体节流）：成功 5 次 = 5 条、失败（forbidden / unavailable）各 5 次 = 5 条
        val screenEveryAudits = ArrayList<Map<String, Any?>>()
        val opsScreenEvery = HiveOps(
            clock = { base },
            trustOps = { listOf(HiveOpsProtocol.OP_SCREEN_SHOW) },
            audit = { screenEveryAudits.add(it) },
            screen = fakeScreen
        )
        repeat(5) { opsScreenEvery.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "审计")) }
        checkEq("ops_screen_audit_every_call_5", 5,
            screenEveryAudits.count { it["op"] == "screen.show" && it["ok"] == true })
        check("ops_screen_audit_every_no_count", screenEveryAudits.none { it.containsKey("count") })
        screenNoAuthAudits.clear()
        repeat(5) { opsScreenNoAuth.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "审计")) }
        checkEq("ops_screen_audit_fail_every_call_5", 5,
            screenNoAuthAudits.count { it["op"] == "screen.show" && it["ok"] == false && it["error"] == "forbidden" })
        screenFail = ScreenShowResult.Fail("unavailable", "手机未打开提示屏页面", retryable = true)
        repeat(5) {
            opsScreenEvery.handle(peerA, HiveOpsProtocol.OP_SCREEN_SHOW, linkedMapOf("text" to "审计"))
        }
        checkEq("ops_screen_audit_unavailable_every_5", 5,
            screenEveryAudits.count { it["op"] == "screen.show" && it["ok"] == false && it["error"] == "unavailable" })
        screenFail = null

        // (h) ScreenBoardCore 状态机（fake clock）
        var boardNow = 1_797_500_000_000L
        val board = ScreenBoardCore(nowMs = { boardNow })
        val board0 = board.snapshot()
        check("board_core_initial_idle", !board0.active && board0.message.isEmpty() &&
            board0.expireAtMs == 0L && board0.seq == 0L)
        check("board_core_show_inactive_false", !board.show("水开了！关火", 10_000L))
        val board1 = board.snapshot()
        check("board_core_inactive_unchanged", !board1.active && board1.message.isEmpty() &&
            board1.expireAtMs == 0L && board1.seq == 0L)
        board.setActive(true)
        check("board_core_active", board.isActive())
        val boardActiveSeq = board.snapshot().seq
        check("board_core_show_active_true", board.show("水开了！关火", 10_000L))
        val boardShown = board.snapshot()
        check("board_core_shown_fields", boardShown.active && boardShown.message == "水开了！关火" &&
            boardShown.expireAtMs == boardNow + 10_000L && boardShown.seq == boardActiveSeq + 1L)
        boardNow += 3_000L
        check("board_core_replace_true", board.show("水开了！关火！快关火！", 30_000L))
        val boardReplaced = board.snapshot()
        check("board_core_replaced_fields", boardReplaced.message == "水开了！关火！快关火！" &&
            boardReplaced.expireAtMs == boardNow + 30_000L && boardReplaced.seq == boardShown.seq + 1L)
        boardNow += 29_999L
        check("board_core_still_shown_before_expire", board.snapshot().message == "水开了！关火！快关火！")
        boardNow += 1L
        val boardExpired = board.snapshot()
        check("board_core_expire_on_snapshot", boardExpired.message.isEmpty() &&
            boardExpired.expireAtMs == 0L && boardExpired.active && boardExpired.seq == boardReplaced.seq + 1L)
        check("board_core_show_again_true", board.show("临时", 5_000L))
        val beforeClearSeq = board.snapshot().seq
        board.clear()
        val boardCleared = board.snapshot()
        check("board_core_clear_idle", boardCleared.message.isEmpty() && boardCleared.expireAtMs == 0L &&
            boardCleared.active && boardCleared.seq == beforeClearSeq + 1L)
        check("board_core_show_before_inactive", board.show("要清掉的", 60_000L))
        board.setActive(false)
        val boardInactive = board.snapshot()
        check("board_core_set_inactive_clears", !boardInactive.active && boardInactive.message.isEmpty() &&
            boardInactive.expireAtMs == 0L)
        val inactiveSeq = boardInactive.seq
        check("board_core_show_after_inactive_false", !board.show("再来", 10_000L))
        checkEq("board_core_inactive_show_seq_unchanged", inactiveSeq, board.snapshot().seq)
        board.setActive(false)
        checkEq("board_core_set_inactive_twice_seq_unchanged", inactiveSeq, board.snapshot().seq)

        // ---- 节点表落盘节流（PATH_OPS 5s：内存每请求更新、盘上最多 1 次/5s；非 ops 照旧每次落盘） ----
        val nDir = tempDir("hive-ops-node-throttle")
        try {
            val pnid = "7a2d3c4e-5f60-4718-9a2b-3c4d5e6f7081"
            val pself = "11111111-2222-4333-8444-555555555555"
            val nts = TrustStore(nDir)
            nts.upsertTrusted(linkedMapOf(
                "peer_node_id" to pnid,
                "peer_identity_public_key" to "pub",
                "key_fingerprint" to "FP-NODE-THROTTLE",
                "peer_name" to "节流测试电脑"
            ))
            val seedTable = HiveNodeTable(pself, nts, nowFn = { base }, dataDir = nDir)
            seedTable.ensurePeerPlaceholder(pnid, base)
            check("nodes_throttle_seed_file", File(nDir, HiveStore.NODES_FILE).isFile)
            val t2 = HiveNodeTable(pself, nts, nowFn = { base + 1_000L }, dataDir = nDir)
            for (i in 0 until 10) {
                t2.recordPeerTraffic(pnid, base + 1_000L + i * 100L, persistIntervalMs = 5_000L)
            }
            val disk1 = HiveStore.loadNodes(nDir).firstOrNull { it["node_id"] == pnid }
            checkEq("nodes_throttle_10_requests_1_write", base + 1_000L, HiveJson.asLong(disk1?.get("last_auth_ms")))
            val mem1 = t2.allRows().firstOrNull { it["node_id"] == pnid }
            checkEq("nodes_throttle_memory_latest_auth", base + 1_900L, HiveJson.asLong(mem1?.get("last_auth_ms")))
            checkEq("nodes_throttle_memory_link_up", "up", mem1?.get("link_status"))
            t2.recordPeerTraffic(pnid, base + 6_000L, persistIntervalMs = 5_000L)
            val disk2 = HiveStore.loadNodes(nDir).firstOrNull { it["node_id"] == pnid }
            checkEq("nodes_throttle_persist_after_5s", base + 6_000L, HiveJson.asLong(disk2?.get("last_auth_ms")))
            t2.recordPeerTraffic(pnid, base + 6_100L)
            val disk3 = HiveStore.loadNodes(nDir).firstOrNull { it["node_id"] == pnid }
            checkEq("nodes_no_throttle_persist_each", base + 6_100L, HiveJson.asLong(disk3?.get("last_auth_ms")))
        } finally {
            nDir.deleteRecursively()
        }

        // ---- TrustStore.getAllowedOps / setAllowedOps：持久化、白名单、撤销、重新配对 ----
        val tDir = tempDir("hive-ops-trust")
        try {
            val nid = "6f1c2b8a-4e5d-4c1a-9b2e-7a3d5c8e9f01"
            val ts = TrustStore(tDir)
            ts.upsertTrusted(linkedMapOf(
                "peer_node_id" to nid,
                "peer_identity_public_key" to "pub",
                "key_fingerprint" to "FP-OPS",
                "peer_name" to "测试电脑"
            ))
            check("ops_trust_initial_empty", ts.getAllowedOps(nid).isEmpty())
            check("ops_trust_set_list_true", ts.setAllowedOps(nid, listOf(HiveOpsProtocol.OP_EVENTS_LIST)))
            checkEq("ops_trust_get_list", listOf("events.list"), ts.getAllowedOps(nid))
            val tsReload = TrustStore(tDir)
            checkEq("ops_trust_persist_reload", listOf("events.list"), tsReload.getAllowedOps(nid))
            check("ops_trust_accept_file_op", tsReload.setAllowedOps(nid, listOf("events.file")) &&
                tsReload.getAllowedOps(nid) == listOf("events.file"))
            check("ops_trust_reject_unknown_op", !tsReload.setAllowedOps(nid, listOf("events.nope")) &&
                tsReload.getAllowedOps(nid) == listOf("events.file"))
            check("ops_trust_reset_list_for_mixed", tsReload.setAllowedOps(nid, listOf("events.list")) &&
                tsReload.getAllowedOps(nid) == listOf("events.list"))
            check("ops_trust_reject_mixed_unknown", !tsReload.setAllowedOps(nid, listOf("events.list", "ops.read")) &&
                tsReload.getAllowedOps(nid) == listOf("events.list"))
            check("ops_trust_set_both_true", tsReload.setAllowedOps(nid, listOf("events.thumb", "events.list")))
            checkEq("ops_trust_get_both", listOf("events.thumb", "events.list"), tsReload.getAllowedOps(nid))
            checkEq("ops_trust_reload_both", listOf("events.thumb", "events.list"), TrustStore(tDir).getAllowedOps(nid))
            val apiRow = tsReload.toApiList().firstOrNull() ?: emptyMap()
            checkEq("ops_trust_api_allowed_ops", listOf("events.thumb", "events.list"), apiRow["allowed_ops"])
            // v2.13：sanitizeAllowedOps/setAllowedOps 按 SUPPORTED_OPS 自动放行两个媒体 op
            check("ops_trust_accept_media_ops",
                tsReload.setAllowedOps(nid, listOf("mic.chunk", "camera.snapshot")) &&
                    tsReload.getAllowedOps(nid) == listOf("mic.chunk", "camera.snapshot"))
            checkEq("ops_trust_media_ops_reload", listOf("mic.chunk", "camera.snapshot"), TrustStore(tDir).getAllowedOps(nid))
            // v2.14：screen.show 白名单自动放行并持久化
            check("ops_trust_accept_screen_op",
                tsReload.setAllowedOps(nid, listOf("screen.show")) &&
                    tsReload.getAllowedOps(nid) == listOf("screen.show"))
            checkEq("ops_trust_screen_op_reload", listOf("screen.show"), TrustStore(tDir).getAllowedOps(nid))
            check("ops_trust_missing_node_false",
                !tsReload.setAllowedOps("00000000-0000-4000-8000-000000000000", listOf("events.list")))
            check("ops_trust_set_empty_true", tsReload.setAllowedOps(nid, emptyList()))
            check("ops_trust_empty_persist", TrustStore(tDir).getAllowedOps(nid).isEmpty())
            tsReload.setAllowedOps(nid, listOf("events.list", "events.thumb"))
            tsReload.markRevoked(nid, "user_revoke")
            check("ops_trust_revoked_set_false", !tsReload.setAllowedOps(nid, listOf("events.list")))
            tsReload.upsertTrusted(linkedMapOf("peer_node_id" to nid, "key_fingerprint" to "FP-OPS"))
            check("ops_trust_repair_resets_empty", tsReload.getAllowedOps(nid).isEmpty())

            // 手工改写的 trust 文件含未知 op：读取时白名单过滤
            val trustFile = File(tDir, "trust/$nid.json")
            val tampered = HiveJson.deepCopyMap(HiveJson.asMap(HiveJson.parse(trustFile.readText())))
            tampered["allowed_ops"] = listOf("events.list", "events.file", 123L, "events.list", "events.thumb")
            HiveStore.atomicWriteBytes(trustFile, HiveJson.toBytes(tampered))
            checkEq("ops_trust_read_filters_unknown", listOf("events.list", "events.file", "events.thumb"),
                TrustStore(tDir).getAllowedOps(nid))
        } finally {
            tDir.deleteRecursively()
        }

        // ---- AuditLog.tail：末 n 条合法记录、坏行跳过、旧→新 ----
        val aDir = tempDir("hive-ops-audit")
        try {
            val al = AuditLog(aDir)
            check("audit_tail_absent_empty", al.tail(5).isEmpty())
            check("audit_tail_nonpositive_empty", al.tail(0).isEmpty() && al.tail(-3).isEmpty())
            al.write("ops", linkedMapOf("peer_node_id" to "p1", "op" to "events.list", "ok" to true, "count" to 1))
            al.write("ops", linkedMapOf("peer_node_id" to "p1", "op" to "events.thumb", "ok" to false, "error" to "forbidden"))
            al.write("allowed_ops_changed",
                linkedMapOf("peer_node_id" to "p1", "before" to listOf("events.list"), "after" to emptyList<String>()))
            val auditFile = File(aDir, "audit.jsonl")
            auditFile.appendText("{broken\n\nnot-json\n", Charsets.UTF_8)
            val tail2 = al.tail(2)
            checkEq("audit_tail2_size", 2, tail2.size)
            checkEq("audit_tail2_oldest_op", "events.thumb", tail2[0]["op"])
            checkEq("audit_tail2_newest_event", "allowed_ops_changed", tail2[1]["event"])
            val tail10 = al.tail(10)
            checkEq("audit_tail_all_valid", 3, tail10.size)
            checkEq("audit_tail_all_first_event", "ops", tail10[0]["event"])
            check("audit_tail_all_have_ts", tail10.all { HiveJson.asLong(it["ts"]) != null })
            checkEq("audit_tail_all_last_after_empty", emptyList<Any?>(), tail10[2]["after"])
        } finally {
            aDir.deleteRecursively()
        }

        // ---- HiveHttp 原样二进制回复（无信封、image/jpeg、Content-Length=字节数）----
        val out = ByteArrayOutputStream()
        HiveHttpCodec.writeResponse(out, 200, jpeg, false, contentType = "image/jpeg")
        val resp = HiveHttpCodec.readResponse(ByteArrayInputStream(out.toByteArray()))
        checkEq("http_raw_status_200", 200, resp.status)
        checkEq("http_raw_content_type_jpeg", "image/jpeg", resp.headers["content-type"])
        checkEq("http_raw_content_length", jpeg.size.toString(), resp.headers["content-length"])
        check("http_raw_body_exact_no_envelope", resp.body.contentEquals(jpeg) &&
            !String(resp.body, Charsets.ISO_8859_1).contains("\"proto\""))

        // ---- HiveHttp extraHeaders：X-* 回读、保留名跳过、值去 CR/LF 且限长 128 ----
        val outFile = ByteArrayOutputStream()
        val longHeaderValue = "v".repeat(200)
        HiveHttpCodec.writeResponse(
            outFile, 200, fileBytes, false,
            contentType = HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO,
            extraHeaders = linkedMapOf(
                "X-File-Size" to "10",
                "X-Offset" to "7",
                "X-Length" to "3",
                "Content-Length" to "999",
                "Content-Type" to "text/evil",
                "Connection" to "close",
                "Cache-Control" to "public",
                "Transfer-Encoding" to "chunked",
                "X-Bad" to "a\r\nb",
                "X-Long" to longHeaderValue
            )
        )
        val respFile = HiveHttpCodec.readResponse(ByteArrayInputStream(outFile.toByteArray()))
        checkEq("http_file_status_200", 200, respFile.status)
        checkEq("http_file_content_type", "video/mp4", respFile.headers["content-type"])
        checkEq("http_file_content_length_actual", "10", respFile.headers["content-length"])
        checkEq("http_file_x_size", "10", respFile.headers["x-file-size"])
        checkEq("http_file_x_offset", "7", respFile.headers["x-offset"])
        checkEq("http_file_x_length", "3", respFile.headers["x-length"])
        check("http_file_reserved_skipped", respFile.headers["transfer-encoding"] == null &&
            respFile.headers["cache-control"] == "no-store" &&
            respFile.headers["connection"] == "keep-alive" &&
            respFile.headers["content-type"] != "text/evil" &&
            respFile.headers["content-length"] == fileBytes.size.toString())
        checkEq("http_file_header_crlf_stripped", "ab", respFile.headers["x-bad"])
        checkEq("http_file_header_value_capped_128", 128, respFile.headers["x-long"]?.length)
        check("http_file_body_exact", respFile.body.contentEquals(fileBytes))
    }
}