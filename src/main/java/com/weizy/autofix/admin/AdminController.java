package com.weizy.autofix.admin;

import com.weizy.autofix.digest.DigestService;
import com.weizy.autofix.exempt.ExemptScope;
import com.weizy.autofix.exempt.ExemptionStore;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.ledger.FixRecordStore.FixRecord;
import com.weizy.autofix.ledger.ResolveStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 管理接口: 标状态、加/停豁免、查台账、手动发日报。
 *
 * 全部是无鉴权的本机接口(服务只监听 localhost)。这是当前部署形态的硬限制:
 * 群里其他人 curl 不到, 所以"人工标记"实际上只有跑服务的人能做。
 * 真要开放给团队, 得先解决两件事 —— 加鉴权、以及把服务部署到大家都能访问的机器上。
 * 在那之前, 卡片上只印本机命令, 不印"群内回复"这种收不到的指令。
 */
@Slf4j
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminController {

    /** 允许人工设置的状态; RECURRED/SILENT 是机器判定, 手工设没有意义 */
    private static final List<ResolveStatus> SETTABLE = List.of(
            ResolveStatus.OPEN, ResolveStatus.FIXING, ResolveStatus.RESOLVED,
            ResolveStatus.IGNORED, ResolveStatus.WONTFIX, ResolveStatus.EXEMPTED);

    private final FixRecordStore ledger;
    private final ExemptionStore exemptions;
    private final DigestService digest;

    /**
     * 标记某个工单的解决状态。
     *
     * 状态解析必须**严格**: ResolveStatus.parse() 对未知值回落 OPEN(那是为脏数据设计的),
     * 用在这里的话, `?to=RESOLVE` 这种拼写错误会静默把问题打回 OPEN —— 用户以为标了已解决,
     * 实际系统认为它还没修, 于是继续按退避重推, 而这个人完全不知道自己标错了。
     */
    @PostMapping("/{afNo}/status")
    public Map<String, Object> markStatus(@PathVariable String afNo,
                                          @RequestParam(name = "to") String to,
                                          @RequestParam(name = "note", required = false) String note) {
        ResolveStatus target;
        try {
            target = ResolveStatus.valueOf(to.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException ex) {
            return error("未知状态: " + to, "可选值", SETTABLE.toString());
        }
        if (!SETTABLE.contains(target)) {
            return error(target + " 由系统自动判定, 不能手工设置", "可选值", SETTABLE.toString());
        }
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        boolean ok = ledger.markStatus(rec.get().fingerprint(), target,
                blankTo(note, "人工标记(" + target + ")"));
        log.info("工单 {} 状态 -> {} (note={})", afNo, target, note);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("fingerprint", rec.get().fingerprint());
        out.put("marked", ok);
        out.put("status", target.name());
        out.put("note", blankTo(note, "人工标记(" + target + ")"));
        if (target == ResolveStatus.EXEMPTED) {
            // 只标状态压不住: 状态绑在指纹上, 同一个历史方法换个异常类型就是新指纹, 会重新刷屏。
            // 提示改用 /admin/{afNo}/exempt, 它会顺手沉淀一条跨发版有效的 LOCATION 规则。
            out.put("hint", "建议改用 POST /admin/" + afNo + "/exempt?reason=... "
                    + "—— 它会额外沉淀一条 LOCATION 规则, 换异常类型也不会复发");
        }
        return out;
    }

    /**
     * 标记豁免, 并自动沉淀一条 LOCATION 规则(类全名#方法)。
     *
     * 为什么要沉淀规则而不是只改状态: 状态绑在**指纹**上, 而同一个历史方法
     * 换个异常类型(NullPointer 变 IllegalState)、或发版后抛出点移动, 就是一个新指纹,
     * 会重新刷屏。LOCATION 规则不含行号、不限异常类型, 才能真正压住"这个功能不治理"。
     *
     * @param sink 是否沉淀 LOCATION 规则(默认 true)。规则比状态宽, 想只压当前指纹就传 false
     */
    @PostMapping("/{afNo}/exempt")
    public Map<String, Object> exempt(@PathVariable String afNo,
                                      @RequestParam(name = "reason", required = false) String reason,
                                      @RequestParam(name = "sink", defaultValue = "true") boolean sink) {
        Optional<FixRecord> rec = ledger.byAfNo(afNo);
        if (rec.isEmpty()) {
            return error("找不到工单 " + afNo, "提示", "先 GET /admin/ledger 看看有哪些");
        }
        FixRecord r = rec.get();
        String why = blankTo(reason, "历史功能不可动(人工标记 " + afNo + ")");
        boolean marked = ledger.markStatus(r.fingerprint(), ResolveStatus.EXEMPTED, why);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("afNo", afNo);
        out.put("fingerprint", r.fingerprint());
        out.put("anchorKey", r.anchorKey());
        out.put("marked", marked);
        out.put("reason", why);
        if (sink) {
            Optional<ExemptionStore.Rule> rule = exemptions.sinkLocation(r.anchorKey(), why);
            out.put("sunkRule", rule.map(ExemptionStore.Rule::label).orElse(null));
            if (rule.isEmpty()) {
                out.put("sinkHint", "该工单没有锚点键(状态标记之前的老数据), 请手动加规则: "
                        + "POST /admin/exemptions?scope=LOCATION&pattern=类全名%23方法&reason=...");
            }
        }
        log.info("工单 {} 已豁免, 沉淀规则={}", afNo, out.get("sunkRule"));
        return out;
    }

    /** 新增豁免规则(source=MANUAL)。reason 建议必填 —— 半年后没人记得为什么加, 就无法判断该不该删 */
    @PostMapping("/exemptions")
    public Map<String, Object> addExemption(@RequestParam(name = "scope") String scope,
                                            @RequestParam(name = "pattern") String pattern,
                                            @RequestParam(name = "reason", required = false) String reason) {
        ExemptScope s = ExemptScope.parse(scope);
        if (s == null) {
            return error("未知粒度: " + scope, "可选值", Arrays.toString(ExemptScope.values()));
        }
        if (pattern == null || pattern.isBlank()) {
            return error("pattern 不能为空", "示例", "LOCATION: Foo#bar 或 com.x.*#create*");
        }
        Optional<ExemptionStore.Rule> rule = exemptions.add(s, pattern, reason, "MANUAL");
        if (rule.isEmpty()) {
            return error("规则写入失败", "排查", "看服务日志里的 '豁免规则新增失败'");
        }
        log.info("新增豁免规则 {}", rule.get().label());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", true);
        out.put("rule", describe(rule.get()));
        if (reason == null || reason.isBlank()) {
            out.put("warn", "未填写 reason, 已记为占位文本。豁免规则最容易变成永久黑洞, 建议补上原因");
        }
        return out;
    }

    /** 停用规则(软删除: 保留 reason 与命中历史, 才能回答"当初为什么加、吞了多少") */
    @PostMapping("/exemptions/{id}/disable")
    public Map<String, Object> disableExemption(@PathVariable long id) {
        return setEnabled(id, false);
    }

    @PostMapping("/exemptions/{id}/enable")
    public Map<String, Object> enableExemption(@PathVariable long id) {
        return setEnabled(id, true);
    }

    private Map<String, Object> setEnabled(long id, boolean enabled) {
        boolean ok = exemptions.setEnabled(id, enabled);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("enabled", enabled);
        out.put("updated", ok);
        if (!ok) {
            out.put("error", "规则 #" + id + " 不存在");
        }
        return out;
    }

    /** 全部豁免规则(含停用), 命中多的靠前 */
    @GetMapping("/exemptions")
    public Map<String, Object> listExemptions() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ExemptionStore.Rule r : exemptions.list()) {
            rows.add(describe(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalHits", exemptions.totalHits());
        out.put("count", rows.size());
        out.put("rules", rows);
        return out;
    }

    /** 台账当前快照(每指纹一行)。status 可过滤, 逗号分隔多个 */
    @GetMapping("/ledger")
    public Map<String, Object> ledgerList(@RequestParam(name = "status", required = false) String status) {
        List<FixRecord> snapshot = ledger.currentSnapshot();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (FixRecord r : snapshot) {
            if (!statusMatches(r.status(), status)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("afNo", r.afNo());
            m.put("service", r.service());
            m.put("env", r.env());
            m.put("exception", r.exception());
            m.put("location", r.location());
            m.put("anchorKey", r.anchorKey());
            m.put("fingerprint", r.fingerprint());
            m.put("status", r.status().name());
            m.put("pushStatus", r.pushStatus());
            m.put("hitCount", r.hitCount());
            m.put("pushCount", r.pushCount());
            m.put("firstSeen", r.firstSeen());
            m.put("lastSeen", r.lastSeen());
            m.put("confidence", r.confidence());
            m.put("note", r.note());
            m.put("reportPath", r.reportPath());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("filter", status);
        out.put("count", rows.size());
        out.put("stats", ledger.stats());
        out.put("records", rows);
        return out;
    }

    /** 全局统计(误报率/治理率的口径都写在这里的返回值上, 不另开接口) */
    @GetMapping("/stats")
    public FixRecordStore.Stats stats() {
        return ledger.stats();
    }

    /** 立即推送日报 */
    @PostMapping("/digest")
    public Map<String, Object> sendDigest() {
        return digest.send();
    }

    /** 只渲染不推送: 调格式时用它, 免得每改一次就往群里发一张 */
    @GetMapping("/digest/preview")
    public Map<String, Object> previewDigest() {
        String card = digest.preview();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chars", card.length());
        out.put("card", card);
        return out;
    }

    private boolean statusMatches(ResolveStatus actual, String filter) {
        if (filter == null || filter.isBlank()) {
            return true;
        }
        for (String part : filter.split(",")) {
            if (actual.name().equalsIgnoreCase(part.trim())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> describe(ExemptionStore.Rule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("scope", r.scope() == null ? "(非法)" : r.scope().name());
        m.put("pattern", r.pattern());
        m.put("reason", r.reason());
        m.put("source", r.source());
        m.put("enabled", r.enabled());
        m.put("hitCount", r.hitCount());
        m.put("lastHitAt", r.lastHitAt());
        return m;
    }

    private Map<String, Object> error(String msg, String hintKey, String hint) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        m.put(hintKey, hint);
        return m;
    }

    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }
}

