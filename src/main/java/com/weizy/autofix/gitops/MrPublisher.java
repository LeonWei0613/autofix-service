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
 * 无 API 凭证时降级 MR_FALLBACK: 分支已推, 返回从远端 URL 推导的仓库链接
 * (人工点开建 MR)——"没有 token"不该让已经完成 90% 的自动修复停在最后一步。
 * Codeup 兼容 GitLab v4 API, 同一份实现两处可用。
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
     * @return outcome: MR_CREATED(带 url) / MR_FALLBACK(带人工入口链接) / API_FAILED
     */
    public MrResult create(String afNo, Path repoPath, String mergeBranch, String title) {
        var mr = props.getMr();
        if (mr.getApiToken() == null || mr.getApiToken().isBlank()
                || mr.getApiUrl() == null || mr.getApiUrl().isBlank()
                || mr.getProjectId() == null || mr.getProjectId().isBlank()) {
            return fallback(afNo, repoPath, mergeBranch);
        }
        try {
            // form 编码: title 可能含中文/换行, 手拼 URL 会翻车
            String form = "source_branch=" + enc(mergeBranch)
                    + "&target_branch=" + enc(mr.getTargetBranch())
                    + "&title=" + enc("fix: " + (title == null ? afNo : title) + " (" + afNo + ")")
                    + "&remove_source_branch=false";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mr.getApiUrl().replaceAll("/+$", "")
                            + "/projects/" + enc(mr.getProjectId()) + "/merge_requests"))
                    .timeout(Duration.ofSeconds(30))
                    .header("PRIVATE-TOKEN", mr.getApiToken())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2) {
                String url = com.fasterxml.jackson.databind.json.JsonMapper
                        .builder().build().readTree(resp.body()).path("web_url").asText("");
                if (!url.isBlank()) {
                    log.info("[{}] MR 已创建: {}", afNo, url);
                    return new MrResult("MR_CREATED", url);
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
                ? "(未配置 mr.api-token; 分支 " + mergeBranch + " 已推, 请在仓库平台手工建 MR 到 b_merge)"
                : url + "/-/merge_requests/new?merge_request[source_branch]=" + enc(mergeBranch)
                + "&merge_request[target_branch]=" + enc(props.getMr().getTargetBranch());
        log.info("[{}] 无 MR API 凭证, 降级贴链接: {}", afNo, link);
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

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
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
