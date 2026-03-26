package com.claw.tagger;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Assigns semantic category labels to a file based on its name, extension,
 * and parent directory name.
 *
 * <p>Two orthogonal label families are produced:
 * <ol>
 *   <li><b>软件研发文档 labels</b> – document-type labels covering common
 *       artifacts in the software-development lifecycle (e.g. "设计文档",
 *       "接口文档", "发版说明", "运维手册"…).</li>
 *   <li><b>Semantic category labels</b> – broad topic clusters inferred by
 *       matching keywords extracted from the file stem and parent directory
 *       name (e.g. "财务", "项目管理", "设计", "代码"…).</li>
 * </ol>
 *
 * <p>All labels are lower-case strings.  The caller can store them as Lucene
 * {@code StringField}s and expose them as facets in the UI.
 */
public final class SemanticTagger {

    // -----------------------------------------------------------------------
    // 软件研发文档类型 keyword → label mapping
    // Covers common document artifacts in the software development lifecycle.
    // Key: lower-case keyword fragment; Value: display label.
    // -----------------------------------------------------------------------
    private static final List<VendorRule> VENDOR_RULES;

    static {
        List<VendorRule> r = new ArrayList<>();

        // ---- 需求文档 ----
        r.add(new VendorRule("需求文档", List.of(
                "需求", "requirement", "prd", "brd", "mrd", "用户故事", "user story",
                "usecase", "用例", "功能需求", "业务需求", "产品需求",
                "需求说明", "需求规格", "需求分析", "需求评审"
        )));

        // ---- 设计文档 ----
        r.add(new VendorRule("设计文档", List.of(
                "设计文档", "设计说明", "设计方案", "design doc", "hld", "lld",
                "概要设计", "详细设计", "系统设计", "架构设计", "数据库设计",
                "接口设计", "模块设计", "技术设计", "方案设计", "技术方案"
        )));

        // ---- 接口文档 ----
        r.add(new VendorRule("接口文档", List.of(
                "接口", "api", "interface", "swagger", "openapi", "restful",
                "接口文档", "接口说明", "接口规范", "api doc", "apidoc",
                "接口定义", "接口规格", "接口联调", "联调文档"
        )));

        // ---- 测试文档 ----
        r.add(new VendorRule("测试文档", List.of(
                "测试", "test", "测试用例", "test case", "测试计划", "test plan",
                "测试报告", "test report", "测试方案", "qa", "质量", "quality",
                "冒烟测试", "smoke test", "回归测试", "regression", "性能测试",
                "压测", "压力测试", "load test", "uat", "验收测试", "缺陷", "bug report"
        )));

        // ---- 发版说明 ----
        r.add(new VendorRule("发版说明", List.of(
                "发版", "发布", "release", "changelog", "change log", "release note",
                "版本说明", "版本日志", "更新日志", "发布说明", "上线说明",
                "版本变更", "hotfix", "patch note", "releaselog", "deploy note",
                "部署说明", "上线记录", "版本记录", "v1", "v2", "v3"
        )));

        // ---- 运维手册 ----
        r.add(new VendorRule("运维手册", List.of(
                "运维", "ops", "operation", "运营手册", "操作手册", "维护手册",
                "运维文档", "运维规范", "运维指南", "巡检", "监控", "alerting",
                "故障处理", "应急预案", "容灾", "disaster", "recovery",
                "部署手册", "安装手册", "install guide", "deployment guide",
                "运维流程", "变更管理", "sre", "devops"
        )));

        // ---- 用户手册 ----
        r.add(new VendorRule("用户手册", List.of(
                "用户手册", "用户指南", "user manual", "user guide", "使用说明",
                "操作指南", "操作说明", "使用手册", "帮助文档", "help doc",
                "入门指南", "快速入门", "quickstart", "getting started",
                "教程", "tutorial", "manual"
        )));

        // ---- 项目管理 ----
        r.add(new VendorRule("项目管理", List.of(
                "项目计划", "project plan", "项目章程", "charter", "wbs",
                "里程碑", "milestone", "甘特", "gantt", "排期", "schedule",
                "进度报告", "周报", "月报", "项目报告", "kickoff", "启动会",
                "pmo", "项目跟踪", "风险", "risk", "项目总结", "复盘"
        )));

        // ---- 架构文档 ----
        r.add(new VendorRule("架构文档", List.of(
                "架构", "architecture", "架构图", "系统架构", "技术架构",
                "微服务", "microservice", "服务治理", "中台", "领域模型",
                "ddd", "domain", "分层", "服务拆分", "组件图", "部署图",
                "拓扑", "topology", "架构方案", "基础设施", "infrastructure"
        )));

        // ---- 数据库文档 ----
        r.add(new VendorRule("数据库文档", List.of(
                "数据库", "database", "db", "erd", "数据字典", "data dictionary",
                "表结构", "schema", "ddl", "数据模型", "er图", "数据库设计",
                "sql", "表设计", "索引设计", "分库", "分表", "数仓",
                "数据规范", "字段说明"
        )));

        // ---- 安全文档 ----
        r.add(new VendorRule("安全文档", List.of(
                "安全", "security", "漏洞", "vulnerability", "渗透", "penetration",
                "安全方案", "安全规范", "安全评估", "风险评估", "等保",
                "加密", "鉴权", "认证", "auth", "权限设计", "访问控制",
                "ssl", "tls", "证书", "密钥管理", "安全基线", "合规"
        )));

        // ---- 代码规范 ----
        r.add(new VendorRule("代码规范", List.of(
                "代码规范", "coding standard", "编码规范", "代码风格", "code style",
                "开发规范", "研发规范", "工程规范", "命名规范", "注释规范",
                "代码评审", "code review", "review checklist", "最佳实践",
                "best practice", "开发指南", "研发手册"
        )));

        // ---- IT运维资料 ----
        r.add(new VendorRule("IT运维资料", List.of(
                "服务器", "server", "linux", "windows server", "网络", "network",
                "防火墙", "firewall", "vpn", "负载均衡", "nginx", "apache",
                "中间件", "middleware", "数据库运维", "备份", "backup",
                "容量规划", "performance tuning", "调优", "日志分析",
                "监控方案", "告警", "k8s", "docker", "容器", "云主机"
        )));

        VENDOR_RULES = Collections.unmodifiableList(r);
    }

    // -----------------------------------------------------------------------
    // Semantic category rules
    // Each rule maps a set of trigger keywords → a category label.
    // Keywords are matched against the lower-cased, tokenised file stem.
    // -----------------------------------------------------------------------
    private static final List<CategoryRule> CATEGORY_RULES;

    static {
        List<CategoryRule> r = new ArrayList<>();

        // Finance / accounting
        r.add(new CategoryRule("财务", Set.of(
                "财务", "finance", "financial", "会计", "accounting", "发票", "invoice",
                "账单", "账目", "报账", "报销", "reimbursement", "预算", "budget",
                "资产", "asset", "负债", "liability", "利润", "profit", "亏损", "loss",
                "税务", "tax", "纳税", "审计", "audit", "成本", "cost", "费用", "expense",
                "salary", "薪资", "工资", "payroll", "收入", "revenue", "营收",
                "billing", "ledger", "cashflow", "现金流", "对账", "reconciliation",
                "凭证", "voucher", "结算", "settlement", "核算", "报表", "statement"
        )));

        // Legal / contract
        r.add(new CategoryRule("合同法务", Set.of(
                "合同", "contract", "协议", "agreement", "法律", "legal", "律师",
                "保密", "nda", "confidential", "版权", "copyright", "专利", "patent",
                "知识产权", "intellectual", "条款", "clause", "授权", "license",
                "采购合同", "服务协议", "框架协议", "保证书", "commitment", "授权书",
                "授权协议", "注册", "证书", "certificate", "公证", "notarization",
                "诉讼", "litigation", "仲裁", "arbitration", "合规", "compliance"
        )));

        // Human resources
        r.add(new CategoryRule("人力资源", Set.of(
                "hr", "human", "resource", "人力", "简历", "resume", "cv",
                "招聘", "recruitment", "hire", "onboard", "入职", "离职",
                "绩效", "performance", "考核", "evaluation", "员工", "employee",
                "staff", "workforce", "培训", "training", "薪酬", "compensation",
                "offer", "组织", "organization", "岗位", "职位", "晋升", "promotion"
        )));

        // Project management
        r.add(new CategoryRule("项目管理", Set.of(
                "project", "项目", "plan", "计划", "roadmap", "里程碑", "milestone",
                "schedule", "排期", "gantt", "甘特", "sprint", "迭代", "release",
                "版本", "kickoff", "启动", "wbs", "task", "任务", "需求", "requirement",
                "prd", "brd", "mrd", "charter", "deliverable", "交付", "验收",
                "pm", "pmo", "agile", "scrum", "kanban", "看板"
        )));

        // Technical design / architecture
        r.add(new CategoryRule("技术方案", Set.of(
                "design", "设计", "architecture", "架构", "系统设计", "方案",
                "solution", "proposal", "technical", "技术", "spec", "规范",
                "接口", "api", "interface", "schema", "数据模型", "datamodel",
                "erd", "uml", "流程图", "flowchart", "sequence", "时序图",
                "prototype", "原型", "wireframe", "mockup", "ddd", "microservice",
                "拆分", "migration", "迁移", "升级", "改造"
        )));

        // Code / development
        r.add(new CategoryRule("代码", Set.of(
                "src", "source", "code", "代码", "程序", "script", "脚本",
                "deploy", "部署", "devops", "ci", "cd", "pipeline", "build",
                "test", "测试", "单元测试", "unittest", "integration", "e2e",
                "debug", "调试", "hotfix", "bugfix", "patch", "refactor",
                "重构", "review", "评审", "pr", "diff", "commit", "changelog",
                "release", "rollback"
        )));

        // Data / analytics / BI
        r.add(new CategoryRule("数据分析", Set.of(
                "data", "数据", "analysis", "分析", "report", "报告",
                "统计", "statistics", "chart", "图表", "dashboard", "看板",
                "excel", "tableau", "powerbi", "bi", "etl", "warehouse",
                "数仓", "dw", "olap", "oltp", "kpi", "metrics", "指标",
                "datasource", "数据源", "可视化", "visualization"
        )));

        // Design / UI / UX
        r.add(new CategoryRule("UI设计", Set.of(
                "ui", "ux", "design", "设计", "prototype", "原型", "sketch",
                "figma", "axure", "xd", "mockup", "wireframe", "style",
                "样式", "组件", "component", "icon", "图标", "banner",
                "logo", "brand", "branding", "交互", "interaction", "视觉",
                "配色", "color", "palette", "字体", "font", "typography"
        )));

        // Operations / manual
        r.add(new CategoryRule("运营", Set.of(
                "运营", "operation", "活动", "activity", "campaign", "promotion",
                "营销", "marketing", "推广", "广告", "ad", "advertisement",
                "内容", "content", "文案", "copy", "seo", "sem", "社群",
                "community", "用户增长", "growth", "拉新", "留存", "retention",
                "转化", "conversion", "crm", "客户", "customer"
        )));

        // Meeting / communication
        r.add(new CategoryRule("会议纪要", Set.of(
                "会议", "meeting", "纪要", "minutes", "memo", "备忘",
                "review", "周报", "weekly", "月报", "monthly", "汇报",
                "ppt", "presentation", "演讲", "slides", "speaker",
                "会议室", "conference", "沟通", "communication"
        )));

        // Product management
        r.add(new CategoryRule("产品", Set.of(
                "product", "产品", "feature", "功能", "需求", "requirement",
                "prd", "user story", "用户故事", "场景", "scenario",
                "用例", "usecase", "迭代", "版本", "roadmap", "规划"
        )));

        // Security
        r.add(new CategoryRule("安全", Set.of(
                "security", "安全", "漏洞", "vulnerability", "cve",
                "penetration", "渗透", "firewall", "防火墙", "antivirus",
                "加密", "encryption", "密钥", "key", "certificate", "证书",
                "ssl", "tls", "oauth", "auth", "认证", "权限", "access control"
        )));

        // Research / academic
        r.add(new CategoryRule("研究报告", Set.of(
                "research", "研究", "调研", "survey", "report", "报告",
                "analysis", "分析", "white paper", "白皮书", "论文", "paper",
                "abstract", "摘要", "study", "investigation", "case study",
                "benchmark", "评测", "测评", "行业报告", "market research"
        )));

        // Training / education
        r.add(new CategoryRule("培训学习", Set.of(
                "training", "培训", "教程", "tutorial", "学习", "learning",
                "课程", "course", "lecture", "视频", "video", "ppt",
                "手册", "manual", "guide", "指南", "文档", "documentation",
                "onboarding", "入职培训", "certification", "认证"
        )));

        CATEGORY_RULES = Collections.unmodifiableList(r);
    }

    // -----------------------------------------------------------------------
    // Token splitter (same as ClawIndexer.TAG_SPLIT for consistency)
    // -----------------------------------------------------------------------
    private static final Pattern TOKEN_SPLIT = Pattern.compile(
            "[_\\-\\s./\\\\\\[\\]()（）【】「」《》,，。；;:：]+|" +
            "(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|" +
            "(?<=[a-zA-Z])(?=[0-9])|(?<=[0-9])(?=[a-zA-Z])"
    );

    private SemanticTagger() {}

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * Compute all semantic labels for a file.
     *
     * @param fileName   file name including extension
     * @param ext        lower-case extension (no dot), e.g. "pdf"
     * @param parentDir  immediate parent directory name (may be null/empty)
     * @return           deduplicated, sorted list of label strings
     */
    public static List<String> tag(String fileName, String ext, String parentDir) {
        if (fileName == null || fileName.isBlank()) return List.of();

        // Derive stem (name without extension)
        String stem = ext.isEmpty() ? fileName
                : stripSuffix(fileName, "." + ext);

        // Lower-case combined text for matching
        String lowerStem = stem.toLowerCase(Locale.ROOT);
        String lowerParent = (parentDir == null ? "" : parentDir).toLowerCase(Locale.ROOT);
        String combined = lowerStem + " " + lowerParent;

        // Tokenise for keyword matching
        String[] tokens = TOKEN_SPLIT.split(combined);
        Set<String> tokenSet = new HashSet<>(Arrays.asList(tokens));

        Set<String> labels = new LinkedHashSet<>();

        // 1. Vendor / software labels
        for (VendorRule rule : VENDOR_RULES) {
            if (matchesAny(combined, tokenSet, rule.keywords())) {
                labels.add(rule.label());
            }
        }

        // 2. Semantic category labels
        for (CategoryRule rule : CATEGORY_RULES) {
            if (matchesAny(combined, tokenSet, rule.keywords())) {
                labels.add(rule.label());
            }
        }

        // 3. Extension-based fallback labels (always applied)
        String extLabel = extLabel(ext);
        if (extLabel != null) labels.add(extLabel);

        List<String> result = new ArrayList<>(labels);
        Collections.sort(result);
        return Collections.unmodifiableList(result);
    }

    /**
     * Convenience overload for cases where parent directory is unavailable.
     */
    public static List<String> tag(String fileName, String ext) {
        return tag(fileName, ext, null);
    }

    /**
     * Returns the complete ordered list of all possible 软件研发文档 labels
     * (for building the UI facet panel without an index scan).
     */
    public static List<String> allVendorLabels() {
        List<String> labels = new ArrayList<>();
        for (VendorRule r : VENDOR_RULES) labels.add(r.label());
        return Collections.unmodifiableList(labels);
    }

    /**
     * Returns the complete ordered list of all possible category labels.
     */
    public static List<String> allCategoryLabels() {
        List<String> labels = new ArrayList<>();
        for (CategoryRule r : CATEGORY_RULES) labels.add(r.label());
        return Collections.unmodifiableList(labels);
    }

    /**
     * Returns a combined meta-list grouped as { "vendor": [...], "category": [...] }
     * for the /api/tags/semantic endpoint.
     */
    public static Map<String, List<String>> allLabelsGrouped() {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put("vendor",   allVendorLabels());
        map.put("category", allCategoryLabels());
        return map;
    }

    // -----------------------------------------------------------------------
    // Private helpers
    // -----------------------------------------------------------------------

    /**
     * Returns true if any keyword in the given set is found in:
     * (a) the token set (exact token match), or
     * (b) the raw combined string as a substring (for multi-word / partial matches).
     */
    private static boolean matchesAny(String combined, Set<String> tokenSet,
                                      Collection<String> keywords) {
        for (String kw : keywords) {
            if (kw.length() < 2) continue; // skip overly short keywords
            String kwLower = kw.toLowerCase(Locale.ROOT);
            // Exact token match (fast)
            if (tokenSet.contains(kwLower)) return true;
            // Substring match for compound keywords (e.g. "sqlserver" in "sql_server")
            if (combined.contains(kwLower)) return true;
        }
        return false;
    }

    /**
     * Extension-based fallback label — broad file-type category.
     * Returns null if no suitable label.
     */
    private static String extLabel(String ext) {
        if (ext == null || ext.isBlank()) return null;
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case "pdf"                              -> "PDF";
            case "doc", "docx", "odt", "rtf"       -> "Word文档";
            case "xls", "xlsx", "ods", "csv", "tsv"-> "表格";
            case "ppt", "pptx", "odp"              -> "演示文稿";
            case "jpg","jpeg","png","gif","bmp",
                 "svg","webp","tiff","tif","heic",
                 "raw","psd","ai","cr2","nef"       -> "图片";
            case "mp4","mkv","avi","mov","wmv",
                 "flv","webm","m4v"                 -> "视频";
            case "mp3","wav","flac","aac","ogg",
                 "m4a","wma"                        -> "音频";
            case "zip","tar","gz","bz2","7z","rar",
                 "xz","lz4","zst","cab","iso","tgz" -> "压缩包";
            case "exe","msi","dmg","pkg","apk","ipa"-> "安装包";
            case "java","kt","scala","py","js","ts",
                 "jsx","tsx","go","rs","cpp","c",
                 "cs","swift","rb","php","lua",
                 "dart","vue","svelte"              -> "源代码";
            case "sql","graphql","proto","thrift"   -> "数据库脚本";
            case "sh","bash","bat","cmd","ps1"      -> "脚本";
            case "json","yaml","yml","toml","xml",
                 "ini","conf","cfg","properties"    -> "配置文件";
            case "md","rst","adoc","tex"            -> "文档";
            case "log","txt"                        -> "文本";
            default                                 -> null;
        };
    }

    private static String stripSuffix(String s, String suffix) {
        if (s.toLowerCase(Locale.ROOT).endsWith(suffix.toLowerCase(Locale.ROOT))) {
            return s.substring(0, s.length() - suffix.length());
        }
        return s;
    }

    // -----------------------------------------------------------------------
    // Inner record types
    // -----------------------------------------------------------------------

    private record VendorRule(String label, List<String> keywords) {}
    private record CategoryRule(String label, Set<String> keywords) {}
}
