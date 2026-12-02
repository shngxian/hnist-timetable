package cn.hnist.timetable.importer

import cn.hnist.timetable.data.TimetableRepo
import cn.hnist.timetable.model.Course
import cn.hnist.timetable.model.NodeTime
import cn.hnist.timetable.model.Timetable
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 实验课一键导入（湖南理工学院教学信息化管理系统，实验选课 211.69.224.126:7100）。
 *
 * 两条访问通路（[ExpImportActivity] 里可选）：
 *  - 校内直连：手机在校园网/校园卡网络下，直接走下面的 [fetchSessions]；
 *  - 校外 WebVPN：家里/流量访问不了内网，必须经 `vpn.hnist.cn` 加密转发。见 [vpnUrl] /
 *    [buildVpnFetchJs]：在 WebView 里登录学校 WebVPN，再在页面内用 fetch 走同源代理，
 *    由浏览器的 Cookie 自动完成 WebVPN 票据 + ASP.NET 会话，不搬 Cookie。
 *
 * 网页端接口流程（两条通路相同）：
 *  1. POST /BaseInfo/Login/ValidateLogin（uname + 加密密码，密码 = AES-ECB 后做两次 base64）
 *  2. POST /BaseInfo/Login/GetRoleUser（选择学生角色，建立会话）
 *  3. POST /XPK/StuCourseElectiveLook/LoadTableInfo（本学期已选的全部实验，即“课表查看”页）
 */
object ExpImporter {

    /** 实验课在课表里的标记：重复导入时先移除上一批，再追加新的。 */
    const val EXP_COURSE_NUMBER = "EXP"

    /** 手动添加课程的标记：重新导入课表时会被保留。 */
    const val MANUAL_COURSE_NUMBER = "MANUAL"

    // ---- 校内直连（校园网 / 办了校园卡才能访问的 211.69.224.126:7100）----
    private const val HOST = "http://211.69.224.126:7100"
    private const val AES_KEY = "1234567891234567"

    // ---- 校外：学校 WebVPN（网瑞达 wengine-vpn，vpn.hnist.cn）----
    /** 实验课系统所在的内网主机与端口（校外必须经 WebVPN 才能访问）。 */
    const val EXP_HOST = "211.69.224.126"
    const val EXP_PORT = 7100
    const val EXP_SCHEME = "http"

    /** 学校 WebVPN 域名（校外访问内网系统的唯一入口）。 */
    const val VPN_HOST = "vpn.hnist.cn"

    /**
     * WebVPN 网页端 `__vpn_host_crypt_key` / `__vpn_host_crypt_iv` 的值（vpn.hnist.cn 实抓）。
     * 注意：不同学校的网瑞达 WebVPN 这个常量不同（常见默认值是全小写 wrdvpnisthebest!），
     * 我校登录页里下发的是大写 WRD 的版本；单测用真实 token 校验过。
     */
    private const val VPN_KEY = "WRDvpnisthebest!"
    private const val VPN_IV = "WRDvpnisthebest!"

    class ExpImportException(message: String) : Exception(message)

    /** 一条实验安排（学生的一次选课）。week 是实验系统自带的官方教学周次（0 = 接口没给）。 */
    data class ExpSession(
        val labName: String,
        val courseName: String,
        val teacher: String,
        val date: LocalDate,
        val start: LocalTime,
        val end: LocalTime,
        val room: String,
        val seat: String,
        val week: Int
    )

    /**
     * 网页端 Login.js 的密码加密：haha.he(Encrypt3(pwd)) = base64(base64(AES-ECB-PKCS7(pwd)))。
     * 注意：ECB 与固定密钥都是学校服务器约定的协议格式（网页端源码原样如此），
     * 这里必须逐字节复刻才能登录，不存在可替换的更强方案。
     */
    fun encryptPassword(raw: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"))
        val b64 = java.util.Base64.getEncoder()
        val first = b64.encodeToString(cipher.doFinal(raw.toByteArray(Charsets.UTF_8)))
        return b64.encodeToString(first.toByteArray(Charsets.UTF_8))
    }

    // ---------- 校外：WebVPN 地址改写（网瑞达 wengine-vpn） ----------
    //
    // 校外（家里/流量）访问不了内网 211.69.224.126:7100，必须先经学校 WebVPN：
    //   https://vpn.hnist.cn/{scheme}[-{port}]/{hex(IV + AES-128-CFB(host))}/{原路径}
    // 其中 WebVPN 的 host 加密是 AES-128-CFB、key=IV=学校登录页下发的常量（不是机密，
    // 只用于防扫站），与网页端 main.js 的 host_crypt 完全一致；用真实 token 单测校验。

    /**
     * 把内网主机名映射成 WebVPN 的加密路径段：`hex(IV + AES-128-CFB(host))`。
     *
     * AES/ECB 只用来实现 CFB-128 的密钥流（keystream = AES-ECB(上一密文块)，首块用 IV），
     * 这样不依赖具体 Provider 对 "AES/CFB/NoPadding" 的支持，Android 各版本结果一致。
     */
    fun vpnHostToken(host: String, key: String = VPN_KEY, iv: String = VPN_IV): String {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val ivBytes = iv.toByteArray(Charsets.UTF_8)
        require(keyBytes.size == 16 && ivBytes.size == 16) { "WebVPN key/iv 必须是 16 字节" }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val plain = host.toByteArray(Charsets.UTF_8)
        val out = ByteArray(plain.size)
        var feedback = ivBytes.copyOf()
        var offset = 0
        while (offset < plain.size) {
            val keystream = ecb.doFinal(feedback)
            val n = minOf(16, plain.size - offset)
            val block = ByteArray(16)
            for (i in 0 until n) {
                out[offset + i] = (plain[offset + i].toInt() xor keystream[i].toInt()).toByte()
                block[i] = out[offset + i]
            }
            feedback = block
            offset += n
        }
        return (ivBytes + out).toHex()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** 校外 WebVPN 登录页（会跳到学校统一身份认证）。 */
    fun vpnLoginUrl(): String = "https://$VPN_HOST/login"

    /** 校外 WebVPN 门户首页：已登录会停在门户，未登录会被重定向到登录页（用于静默探测会话）。 */
    fun vpnHomeUrl(): String = "https://$VPN_HOST/"

    /** 实验课系统经 WebVPN 的基础地址（不含后续路径）。 */
    fun vpnBaseUrl(
        host: String = EXP_HOST,
        port: Int = EXP_PORT,
        scheme: String = EXP_SCHEME
    ): String {
        val portPart = if (port in 1..65535) "-$port" else ""
        return "https://$VPN_HOST/$scheme$portPart/${vpnHostToken(host)}"
    }

    /**
     * 把内网路径改写成校外可访问的 WebVPN 地址。
     * 例：`/BaseInfo/Index/` → `https://vpn.hnist.cn/http-7100/<token>/BaseInfo/Index/`
     */
    fun vpnUrl(
        path: String,
        host: String = EXP_HOST,
        port: Int = EXP_PORT,
        scheme: String = EXP_SCHEME
    ): String {
        val p = if (path.startsWith("/")) path else "/$path"
        return vpnBaseUrl(host, port, scheme) + p
    }

    /**
     * 校外模式在 WebView 里执行的三步抓取脚本（与校内直连同一套接口）。
     *
     * 必须放在 WebVPN 页面里跑：fetch 是同源（vpn.hnist.cn）请求，浏览器会自动带上
     * WebVPN 的登录票据和实验系统的 ASP.NET 会话 Cookie，不需要在 App 里搬 Cookie。
     * 结果通过 `ExpBridge.ok(JSON)` / `ExpBridge.fail(JSON)` 回调给 ExpImportActivity。
     */
    fun buildVpnFetchJs(uname: String, password: String): String {
        val base = JSONObject.quote(vpnBaseUrl())
        val user = JSONObject.quote(uname)
        val pwd = JSONObject.quote(encryptPassword(password))
        return """
            (function () {
              var base = $base, user = $user, pwd = $pwd;
              function post(path, body) {
                return fetch(base + path, {
                  method: 'POST',
                  credentials: 'same-origin',
                  headers: {
                    'Content-Type': 'application/x-www-form-urlencoded',
                    'X-Requested-With': 'XMLHttpRequest'
                  },
                  body: body
                }).then(function (r) {
                  return r.text().then(function (t) {
                    return { status: r.status, url: r.url || '', text: t };
                  });
                });
              }
              function expired(r) { return r.status === 401 || r.status === 403 || /\/login(\?|$)/.test(r.url); }
              post('/BaseInfo/Login/ValidateLogin',
                   'uname=' + encodeURIComponent(user) + '&pwd=' + encodeURIComponent(pwd) + '&checkcode=')
                .then(function (r) {
                  if (expired(r)) { ExpBridge.fail(JSON.stringify({ kind: 'vpn', message: '' })); return null; }
                  var login;
                  try { login = JSON.parse(r.text); }
                  catch (e) { ExpBridge.fail(JSON.stringify({ kind: 'bad', message: '' })); return null; }
                  if (!login.IsSuccess) {
                    ExpBridge.fail(JSON.stringify({ kind: 'login', message: login.Data || '' }));
                    return null;
                  }
                  return post('/BaseInfo/Login/GetRoleUser', 'user=' + encodeURIComponent(user) + '&js=')
                    .then(function () {
                      return post('/XPK/StuCourseElectiveLook/LoadTableInfo',
                                  'page=1&rows=200&CourseID=&weeks=&labID=&weekID=&ddCourseName=&ddLabName=&ddWeeks=&ddWeek=');
                    })
                    .then(function (r2) {
                      if (expired(r2)) { ExpBridge.fail(JSON.stringify({ kind: 'vpn', message: '' })); return; }
                      var body = (r2.text || '').replace(/^\uFEFF/, '');
                      if (r2.status !== 200 || body.indexOf('"rows"') < 0) {
                        ExpBridge.fail(JSON.stringify({ kind: 'bad', message: '' + r2.status }));
                        return;
                      }
                      ExpBridge.ok(body);
                    });
                })
                .catch(function (e) {
                  ExpBridge.fail(JSON.stringify({ kind: 'js', message: '' + (e && e.message ? e.message : e) }));
                });
            })()
        """.trimIndent()
    }

    // ---------- 解析与合并（不依赖网络，可单测） ----------

    /** 解析 LoadTableInfo 的返回 JSON。 */
    fun parseSessions(json: String): List<ExpSession> {
        val root = JSONObject(json)
        val arr = root.optJSONArray("rows") ?: return emptyList()
        val list = mutableListOf<ExpSession>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dateText = o.optString("ClassDate").trim().split(" ").firstOrNull() ?: continue
            // ClassDate 形如 2026/9/22（非零填充），手动拆解成年月日
            val date = runCatching {
                val p = dateText.split("/").map { it.toInt() }
                LocalDate.of(p[0], p[1], p[2])
            }.getOrNull() ?: continue
            val start = parseTime(o.optString("StartTime")) ?: continue
            val end = parseTime(o.optString("EndTime")) ?: continue
            list += ExpSession(
                labName = o.optString("LabName").trim(),
                courseName = o.optString("CourseName").trim(),
                teacher = cleanTeacher(o.optString("UserName")),
                date = date,
                start = start,
                end = end,
                room = o.optString("ClassRoom").trim(),
                seat = o.optString("SeatNo").trim(),
                week = o.optString("Weeks").trim().toIntOrNull() ?: 0
            )
        }
        return list.distinctBy { "${it.labName}|${it.courseName}|${it.date}|${it.start}|${it.room}|${it.seat}" }
    }

    private fun parseTime(text: String): LocalTime? {
        val parts = text.trim().split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        if (h !in 0..23 || m !in 0..59) return null
        return LocalTime.of(h, m)
    }

    fun cleanTeacher(raw: String): String =
        raw.replace("*", " ").split(" ").filter { it.isNotBlank() }.joinToString(" ")

    /**
     * 把实验的上课时间段映射到节次：与某节重叠超过该节时长一半的都算进去。
     * 如晚上 19:30-21:00 恰好落在第 9-10 节（19:30-20:15 / 20:25-21:10）。
     */
    fun mapNodes(start: LocalTime, end: LocalTime, nodeTimes: List<NodeTime>): Pair<Int, Int>? {
        var first: Int? = null
        var last = 0
        for (n in nodeTimes.sortedBy { it.node }) {
            val ns = parseTime(n.start) ?: continue
            val ne = parseTime(n.end) ?: continue
            val overlapStart = maxOf(start, ns)
            val overlapEnd = minOf(end, ne)
            if (!overlapEnd.isAfter(overlapStart)) continue
            val nodeLen = Duration.between(ns, ne).seconds
            val overlap = Duration.between(overlapStart, overlapEnd).seconds
            if (nodeLen == 0L || overlap * 2 >= nodeLen) {
                if (first == null) first = n.node
                last = n.node
            }
        }
        first ?: return null
        return first to (last - first + 1)
    }

    /**
     * 合并进现有课表：移除上一批实验课，按官方周次追加。
     *
     * 周次以实验系统自带的 `Weeks` 为准（那是学校官方教学周）；如果据此反推出的
     * “第 1 周周一”和本地开学日期对不上（本地日期被带偏过，比如差了一周），
     * 会自动把本地开学日期校正回来，实验课和整张课表的周次随之对齐。
     */
    fun merge(timetable: Timetable, sessions: List<ExpSession>): Timetable {
        // 校历核实的开学日期是权威源（学期名匹配上时）；否则用本地日期
        val localStart = UrpParser.CALENDAR_START_DATES[timetable.semesterName]
            ?.let { s -> runCatching { LocalDate.parse(s) }.getOrNull() }
            ?: runCatching { LocalDate.parse(timetable.startDate) }.getOrNull()
        // 反推官方“第 1 周周一”：实验日期所在周的周一，往回数 (week-1) 周
        val impliedStarts = sessions.filter { it.week >= 1 }
            .map { it.date.with(DayOfWeek.MONDAY).minusWeeks((it.week - 1).toLong()) }
            .distinct()
        val start = when {
            impliedStarts.size == 1 -> impliedStarts[0]   // 官方周次一致 → 以学校为准
            localStart != null -> localStart
            else -> null
        }
        val kept = timetable.courses.filterNot { it.courseNumber == EXP_COURSE_NUMBER }
        val expCourses = mutableListOf<Course>()
        for (s in sessions) {
            val week = s.week.takeIf { it >= 1 }
                ?: start?.let { TimetableRepo.weekOf(it, s.date) }
                ?: continue
            if (week < 1) continue
            val nodes = mapNodes(s.start, s.end, timetable.nodeTimes) ?: continue
            val roomText = listOf(s.room, if (s.seat.isBlank()) "" else "${s.seat}座")
                .filter { it.isNotBlank() }.joinToString(" ")
            expCourses += Course(
                courseName = s.labName,
                courseNumber = EXP_COURSE_NUMBER,
                sequence = "",
                teacher = s.teacher,
                credit = 0.0,
                property = "实验",
                examType = "",
                day = s.date.dayOfWeek.value,
                startNode = nodes.first,
                nodeCount = nodes.second,
                weeks = listOf(week),
                weekDesc = "第${week}周 ${s.start}-${s.end}" + if (s.room.isBlank()) "" else " ${s.room}",
                campus = "",
                building = "",
                room = roomText,
                colorIndex = 11
            )
        }
        val maxUsed = (kept + expCourses).maxOfOrNull { it.weeks.max() } ?: 0
        return timetable.copy(
            startDate = start?.toString() ?: timetable.startDate,
            totalWeeks = maxOf(timetable.totalWeeks, maxUsed).coerceAtMost(30),
            courses = (kept + expCourses).sortedWith(compareBy({ it.day }, { it.startNode }))
        )
    }

    // ---------- 网络（校内直连） ----------

    fun fetchSessions(uname: String, password: String): List<ExpSession> {
        fun post(path: String, body: String): String {
            val conn = URL(HOST + path).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.doOutput = true   // IIS 要求 POST 必须带 Content-Length，空体也要写 0 字节
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
                // Cookie 由全局 CookieHandler（见 ExpImportActivity）自动携带：登录会先后发
                // ASP.NET_SessionId 和 .ASPXAUTH 两个 Cookie，缺一个都会被当成未登录
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                return stream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
            } finally {
                conn.disconnect()
            }
        }

        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        val login = JSONObject(
            post(
                "/BaseInfo/Login/ValidateLogin",
                "uname=${enc(uname)}&pwd=${enc(encryptPassword(password))}&checkcode="
            )
        )
        if (!login.optBoolean("IsSuccess")) {
            val reason = login.optString("Data")
            throw ExpImportException(
                when {
                    reason.contains("验证码") -> "学校要求输验证码，请用“湖理网站”里的实验课系统入口登录网页版"
                    reason.isNotBlank() -> reason
                    else -> "实验课系统登录失败，请检查账号密码"
                }
            )
        }
        post("/BaseInfo/Login/GetRoleUser", "user=${enc(uname)}&js=")

        val data = post(
            "/XPK/StuCourseElectiveLook/LoadTableInfo",
            "page=1&rows=200&CourseID=&weeks=&labID=&weekID=&ddCourseName=&ddLabName=&ddWeeks=&ddWeek="
        )
        val sessions = parseSessions(data)
        if (sessions.isEmpty()) throw ExpImportException("实验课系统里没有查到本学期已选的实验（如本学期实验已完成或已退课，属正常）")
        return sessions
    }
}
