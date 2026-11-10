package com.weizy.autofix.gitops;

import com.weizy.autofix.config.AutoFixProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

/**
 * MR 发布(V2.2): 目标恒为 b_merge, 源 merge/AF-{afNo}。
 *
 * 云效 Codeup 走 OpenAPI(oapi v1)而非 GitLab 兼容层——实测 codeup.aliyun.com/api/v4
 * 会 302 跳登录, 中心版统一接入点 openapi-rdc.aliyuncs.com + x-yunxiao-token 头(pt-令牌)。
 * repositoryId 按服务映射(project-ids), 未映射服务降级。
 *
 * 无凭证/未映射时降级 MR_FALLBACK: 分支已推, 返回从远端 URL 推导的仓库链接
 * (人工点开建 MR)——"没有 token"不该让已经完成 90% 的自动修复停在最后一步。
 */
@Slf4j
@Component
public class MrPublisher {

    private final AutoFixProperties props;
    private volatile HttpClient http;

    public MrPublisher(AutoFixProperties props) {
        this.props = props;
    }

    /**
     * @param service 错误所属服务(logstore 名), 用于查 project-ids 映射
     * @return outcome: MR_CREATED(带 url) / MR_FALLBACK(带人工入口链接) / API_FAILED
     */
    public MrResult create(String afNo, String service, Path repoPath, String mergeBranch, String title) {
        var mr = props.getMr();
        String projectId = mr.getProjectIds().get(service);
        if (mr.getApiToken() == null || mr.getApiToken().isBlank()
                || mr.getOrganizationId() == null || mr.getOrganizationId().isBlank()
                || projectId == null || projectId.isBlank()) {
            return fallback(afNo, repoPath, mergeBranch);
        }
        try {
            // body 用 Jackson 拼: title 含中文/引号, 手拼 JSON 会转义翻车(同 form 编码教训)
            String body = com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                    .writeValueAsString(java.util.Map.of(
                            "sourceBranch", mergeBranch,
                            "targetBranch", mr.getTargetBranch(),
                            "sourceProjectId", Long.parseLong(projectId),
                            "targetProjectId", Long.parseLong(projectId),
                            // title 为空时不能再拼一遍 afNo: 那会得到 "fix: AF-x (AF-x)"
                            // 这种工单号重复、信息量为零的标题(首次真实交付就踩到了)
                            "title", title == null || title.isBlank()
                                    ? "fix: " + afNo
                                    : "fix: " + title + " (" + afNo + ")",
                            "description", "AutoFix " + afNo + " 自动修复(半自动闭环: 人工合入后"
                                    + " POST /admin/" + afNo + "/merged 闭环台账)"));
            String url = mr.getApiUrl().replaceAll("/+$", "")
                    + "/oapi/v1/codeup/organizations/" + mr.getOrganizationId()
                    + "/repositories/" + projectId + "/changeRequests";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("x-yunxiao-token", mr.getApiToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) {
                var node = com.fasterxml.jackson.databind.json.JsonMapper
                        .builder().build().readTree(resp.body());
                // detailUrl 精确到 MR 页; 旧字段 webUrl 兕底
                String u = node.path("detailUrl").asText("");
                if (u.isBlank()) {
                    u = node.path("webUrl").asText("");
                }
                if (!u.isBlank()) {
                    log.info("[{}] MR 已创建: {}", afNo, u);
                    return new MrResult("MR_CREATED", u);
                }
            }
            log.error("[{}] MR API 返回异常 HTTP {}: {}", afNo, resp.statusCode(),
                    resp.body().length() > 300 ? resp.body().substring(0, 300) : resp.body());
            return new MrResult("API_FAILED", "MR API HTTP " + resp.statusCode() + "(分支已推, 可人工建 MR)");
        } catch (Exception ex) {
            log.error("[{}] MR 创建失败: {}", afNo, ex.getMessage());
            return new MrResult("API_FAILED", "MR API 调用失败: " + ex.getMessage() + "(分支已推, 可人工建 MR)");
        }
    }

    private MrResult fallback(String afNo, Path repoPath, String mergeBranch) {
        String url = repoWebUrl(repoPath);
        String link = url == null
                ? "(未配置 mr 凭证或服务未映射 project-ids; 分支 " + mergeBranch + " 已推, 请在仓库平台手工建 MR 到 b_merge)"
                : url + "/change/list";
        log.info("[{}] 无 MR API 凭证/未映射, 降级贴链接: {}", afNo, link);
        return new MrResult("MR_FALLBACK", link);
    }

    /** 从主仓库 origin remote 推导 web 入口(git@host:ns/repo.git -> https://host/ns/repo) */
    String repoWebUrl(Path repoPath) {
        GitCommand.Out out = GitCommand.run(repoPath, 15, "remote", "get-url", "origin");
        if (!out.ok() || out.stdout() == null || out.stdout().isBlank()) {
            return null;
        }
        String remote = out.stdout().strip().split("\n")[0];
        if (remote.startsWith("git@")) {
            // git@codeup.aliyun.com:ns/repo.git -> https://codeup.aliyun.com/ns/repo
            String s = remote.substring(4);
            int colon = s.indexOf(':');
            if (colon > 0) {
                return "https://" + s.substring(0, colon) + "/" + stripGitSuffix(s.substring(colon + 1));
            }
        }
        if (remote.startsWith("http")) {
            return stripGitSuffix(remote);
        }
        return null;
    }

    private static String stripGitSuffix(String s) {
        return s.endsWith(".git") ? s.substring(0, s.length() - 4) : s;
    }

    private HttpClient client() {
        if (http == null) {
            synchronized (this) {
                if (http == null) {
                    http = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .build();
                }
            }
        }
        return http;
    }

    public record MrResult(String outcome, String url) {
    }
}
