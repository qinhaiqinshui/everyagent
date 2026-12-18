package dev.everyagent.worker.proto;

/**
 * worker 侧 RPC 方法名(业务域,归 worker;contract 只留信封)。
 */
public final class RpcMethods {

    public static final String TASKS_LIST = "tasks.list";
    /** 运行任务:不传 taskId=新建(workspace 必填),传 taskId=载入老任务历史续跑(运行中则入队)。 */
    public static final String TASK_RUN = "task.run";
    /** 任务流纯拉取:按 seq 增量/翻页拉取任务事件,支持长轮询挂起等待新事件(参数见前端 task-poll 类型)。 */
    public static final String TASK_POLL = "task.poll";
    /** 任务轮次索引拉取:一次返回 rounds.jsonl 全部轮 + 运行中未闭合轮(open);旧任务首次调用惰性全量生成落盘。 */
    public static final String TASK_ROUNDS = "task.rounds";
    /** 轮尾一次性拉取:按轮起点(startSeq)取该轮末尾 limit 条事件用于初始渲染(磁盘∪内存,同 seq 以内存为准、同 seq 组不拆批)。 */
    public static final String TASK_ROUND_TAIL = "task.roundTail";
    /** 任务下全部 agent 台账拉取(主 agent + 全部派生 agent,含审议 agent;live 读内存台账、冷任务读 agents.json)。 */
    public static final String TASK_AGENTS = "task.agents";
    public static final String TASK_CANCEL = "task.cancel";
    public static final String TASK_DELETE = "task.delete";
    /**
     * 任务数据目录路径拉取(前端任务列表右键「复制任务路径」):
     * 返回 workspaces/&lt;workspaceId&gt;/tasks/&lt;taskId&gt;/ 在 worker 宿主上的绝对路径,按需随取随发。
     */
    public static final String TASK_DATA_DIR = "task.dataDir";
    /** 队列快照拉取：返回当前排队中的任务列表及位置。 */
    public static final String TASK_QUEUE_LIST = "task.queueList";
    /** 删除某条队列输入(参数 taskId, index)。 */
    public static final String TASK_QUEUE_REMOVE = "task.queueRemove";
    /** 移动(重排)某条队列输入(参数 taskId, fromIndex, toIndex)。 */
    public static final String TASK_QUEUE_MOVE = "task.queueMove";
    public static final String CONFIG_GET = "config.get";
    /** 重新读取模型配置(重新解析 worker.models,应用用户在外部 YAML 中的修改)。 */
    public static final String CONFIG_RELOAD = "config.reload";
    /** 新增模型配置(写入 application-worker.yaml 的 worker.models 并热重建;广播 config.changed{keys:["models"]})。 */
    public static final String CONFIG_MODEL_ADD = "config.model.add";
    /** 删除模型配置(参数 configId;同步落盘并热重建)。 */
    public static final String CONFIG_MODEL_REMOVE = "config.model.remove";
    /** 更新模型配置(参数同 add,按 configId 定位;apiKey 留空=保持不变;同步落盘并热重建)。 */
    public static final String CONFIG_MODEL_UPDATE = "config.model.update";
    /** 全量 skill 清单(目录扫描) + 各自「自动暴露」配置(设置页表格数据源)。 */
    public static final String SKILL_LIST = "skill.list";
    /** 覆盖式设置某 skill 的暴露配置(参数 skillId + blacklist:[root,...] + whitelist:[root,...])。 */
    public static final String SKILL_EXPOSURE_SET = "skill.exposure.set";
    /** 导出整个 skill 目录为 zip(按 fs.readRaw 同款分批语义回传;设置页「Skill 列表」导出按钮)。 */
    public static final String SKILL_EXPORT = "skill.export";
    /** 导入 skill zip(参数 contentBase64;解压进 skillsDir 后失效 SkillCatalog 缓存并广播 config.changed{keys:["skills"]})。 */
    public static final String SKILL_IMPORT = "skill.import";
    public static final String WORKSPACES_LIST = "workspaces.list";
    public static final String WORKSPACES_ADD = "workspaces.add";
    public static final String WORKSPACES_REMOVE = "workspaces.remove";
    /** 注册工作区外部授权根(参数 workspace + path;目录→自身、文件→父目录,过宽根拒收,去重/包含吸收)。 */
    public static final String WORKSPACES_ADD_EXTERNAL_ROOT = "workspaces.addExternalRoot";
    /** 启动自检缺失工作区落定:action=delete(删除注册+级联任务数据)/redirect(纠正到新目录)。 */
    public static final String WORKSPACES_RESOLVE_MISSING = "workspaces.resolveMissing";
    public static final String FS_LIST = "fs.list";
    /** 定位文件/目录(懒加载):沿路径逐段 stat 返回节点链,旁支零查找。 */
    public static final String FS_REVEAL = "fs.reveal";
    /** 在运行 worker 的宿主系统文件管理器中选中目标(对标 VSCode Reveal in File Explorer)。 */
    public static final String FS_REVEAL_IN_OS = "fs.revealInOs";
    /**
     * 列出工作区内最近编辑的文件(架构 §5.5):必带 workspace,只读 jailed;文件枚举遵循
     * .gitignore(内置 rg --files,rg 缺失回退 walkFileTree 降级,scanMode 标注),按文件
     * 修改时间降序返回前 N 个(limit 可选默认 5,钳 1..50),应答 {workspace, scanMode,
     * truncated, files:[{path(相对根,正斜杠), name, dir, size, modifiedTs, createdTs}]}。
     */
    public static final String FS_RECENT = "fs.recent";
    public static final String FS_READ = "fs.read";
    public static final String FS_WRITE = "fs.write";
    public static final String FS_MKDIR = "fs.mkdir";
    public static final String FS_MOVE = "fs.move";
    public static final String FS_DELETE = "fs.delete";
    /**
     * 递归复制文件/目录(参数 from/to,工作区内相对路径;资源树「复制/粘贴」对标
     * VSCode explorer 的 Copy/Paste):目标已存在拒绝(前端生成「- 副本」后缀重试),
     * 目标位于源子树内拒绝(防递归复制爆盘),符号链接按链接自身复制(NOFOLLOW)。
     */
    public static final String FS_COPY = "fs.copy";
    /** 浏览目录(方案 B:列盘符/根,再逐层列子目录;不经 workspace 沙箱,依赖 worker 进程权限)。 */
    public static final String FS_BROWSE = "fs.browse";
    /** 按机器绝对路径读取文件(Raw 系列合法根校验,§5.5;文件标签页用户操作,非 AI 工具调用)。 */
    public static final String FS_READ_RAW = "fs.readRaw";
    /** 按机器绝对路径写入文件(Raw 系列合法根校验,§5.5;文件标签页用户保存,非 AI 工具调用)。 */
    public static final String FS_WRITE_RAW = "fs.writeRaw";
    /** 按机器绝对路径获取文件属性(Raw 系列合法根校验,§5.5;文件标签页用户操作专用)。 */
    public static final String FS_STAT_RAW = "fs.statRaw";
    /**
     * 按机器绝对路径做「定位-替换」写(Raw 系列合法根校验,§5.5;文件差异标签页「回滚」专用):
     * 参数 {path, oldContent, newContent, deleteWhenEmpty?}。行尾宽容定位 oldContent 的唯一出现
     * (与 update_file 工具同语义,未找到/出现多次一律 BAD_PARAMS),原位替换为按文件主导行尾
     * 转写的 newContent 后 AtomicFiles 原子落盘;deleteWhenEmpty=true 且匹配段覆盖全文件、
     * newContent 为空时删除文件(回滚「新建文件」)。前端语义 = 反向 update_file:oldContent=差异
     * 新文本、newContent=差异旧文本,目标内容已被其他修改时不再命中 → 回滚失败,绝不按行号盲改。
     */
    public static final String FS_REPLACE_RAW = "fs.replaceRaw";
    /**
     * 注册 Raw 系列会话级用户放行目录(§5.5):前端收到 SANDBOX_DENIED 弹确认框、
     * 用户显式确认后调用;文件→取所在目录,放行粒度=目录 realpath,会话级内存态。
     */
    public static final String FS_GRANT_RAW_ROOT = "fs.grantRawRoot";

    // ---- 内嵌终端(§7.18) ----

    /** 打开终端会话:workspace+termId+path+cols+rows+可选 shell,返回 {termId, pid}。 */
    public static final String TERM_OPEN = "term.open";
    /** 写入终端:termId+data(base64)。 */
    public static final String TERM_INPUT = "term.input";
    /** 调整终端尺寸:termId+cols+rows。 */
    public static final String TERM_RESIZE = "term.resize";
    /** 关闭终端会话:termId。 */
    public static final String TERM_CLOSE = "term.close";

    /** 统一搜索(架构 §5.5/§8.5):入参仅 workspace(必填,jailed)/pattern/kinds?(可选 string[],缺省=全部已注册 provider)/filters?(不透明参数袋,核心不解释);核心遍历 SearchProvider 注册表(按 kinds 数据过滤)→ 触发 → 按 kind+位置键去重聚合,应答 {matchCount, truncated, items:[...]},大结果复用 fs.read 的 rpc.data 分批 + 末帧 ok 汇总。 */
    public static final String SEARCH = "search";
    /** 斜杠命令清单(动态注册,数据来源下沉 worker;前端只负责渲染与插入)。 */
    public static final String SLASH_LIST = "slash.list";
    /** 斜杠命令选中:携带 token 与 taskId 触发条目 selectHandler(taskId 可空=草稿态,不写任务 meta)。 */
    public static final String SLASH_SELECT = "slash.select";
    /** 斜杠命令取消:胶囊/⌧(内联✕)移除时触发条目 cancelHandler(taskId 可空=草稿取消/内联✕,不写任务 meta)。 */
    public static final String SLASH_CANCEL = "slash.cancel";
    /** 把任务相关 opaque token 以其 payload 注入(按 payload 落地/还原 token 携带的数据)。 */
    public static final String SLASH_TASK_TOKENS_APPLY = "slash.taskTokens.apply";
    /** 拉取任务的全部 slash 任务级 token(返回 { tokens: [...] })。 */
    public static final String SLASH_TASK_TOKENS_LIST = "slash.taskTokens.list";
    /** @ 文件搜索(后端做子序列模糊匹配 + 隐藏规则 + 截断 10 条,前端零递归)。 */
    public static final String MENTION_QUERY = "mention.query";
    public static final String SYS_METHODS = "sys.methods";
    public static final String SYS_INFO = "sys.info";
    /**
     * 本 worker 的 hub 连接清单(只读展示):应答 {hubs:[{url, connected, local}]},不含任何凭据。
     * 设置页「连接到远程 Hub」弹窗据此展示「该 worker 已连接到的 hub(含本地)」。
     */
    public static final String SYS_HUBS = "sys.hubs";
    /** 重启 worker 进程(自重启:优雅关闭后以重建的启动命令重新拉起,架构 §5.5)。 */
    public static final String WORKER_RESTART = "worker.restart";

    /** 读取用户偏好(全部 key-value,如主题等;落盘 preferences.json)。 */
    public static final String PREF_GET = "pref.get";
    /** 写入用户偏好(参数 key + value;写盘后广播 config.changed{keys:["preferences"]})。 */
    public static final String PREF_SET = "pref.set";

    // ── 插件管理 ──
    /** 列出已加载的插件清单。 */
    public static final String PLUGIN_LIST = "plugin.list";
    /** 安装插件（从 .eap 文件解压到 plugins 目录）。 */
    public static final String PLUGIN_INSTALL = "plugin.install";
    /** 卸载插件（从 plugins 目录删除，内置插件不可卸载）。 */
    public static final String PLUGIN_UNINSTALL = "plugin.uninstall";
    /** 启用插件。 */
    public static final String PLUGIN_ENABLE = "plugin.enable";
    /** 禁用插件。 */
    public static final String PLUGIN_DISABLE = "plugin.disable";
    /** 读取外部插件源码文件（参数 pluginId + path）。 */
    public static final String PLUGIN_WEB_SOURCE = "plugin.webSource";
    /** 读取插件目录内二进制资源（扩展图标等，参数 pluginId + path，返回 mime + base64）。 */
    public static final String PLUGIN_ASSET = "plugin.asset";

    private RpcMethods() {
    }
}
