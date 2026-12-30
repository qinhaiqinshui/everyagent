# skill 工具桥接器改造（自动暴露 → 常驻桥接工具）

## 目标
废弃「读取知识包后动态把工具定义追加进请求 tools 数组」的自动暴露机制（模型厂商缓存不刷新中途新增的工具定义，模型不知道怎么调用），改为提供一个**常驻**桥接工具 `skill_tool`：从第一轮起就在工具列表中，模型经它转发调用 skill 知识包提到但未列入工具列表的工具；前端对桥接调用做特殊展示——展示真实调用的工具名，桥接器仅作徽标说明。

## 背景与根因
- 改版提交 `56bc54ff`（skill 工具自动暴露）：read_file 读取知识包 → `SkillToolExposeInterceptor` 写 exposedTools（内存 + `AgentLedger` 落盘 agents.json）→ 下一轮 `AgentRunner` 组装期把 `exposedTools ∩ hidden 池` 的工具以完整定义并入请求 tools 数组。
- 实测问题：tools 数组在会话中途变化，部分模型厂商（prompt cache）不刷新，模型仍按旧工具列表生成 → 不知道新工具存在、无法发起调用。
- 桥接器常驻（每轮请求 tools 数组完全不变）→ 缓存稳定；hidden 池下行（`PerCallToolCallingManager.HIDDEN_TOOLS_KEY`）与「模型按文档直调也能命中执行」的兜底解析**保留不动**。

## 关键设计决策（用户已确认 2026-XX-XX 会话）
| # | 决策点 | 定案 |
|---|--------|------|
| D1 | 桥接工具命名 | **`run_tool`**（用户指定） |
| D2 | 模型如何获知工具参数 | skill 文档补全工具签名（回补 56bc54ff 删掉的参数说明） |
| D3 | plugin-api `AgentContext.exposeTools` | 直接删除（内部契约，三层同步改） |
| D4 | 前端展示形态 | 专用视图：真实工具名为主展示 + 「经 run_tool 桥接」小徽标 |

## 桥接器行为规格
- 工具名定案：`run_tool`。
- 工具定义（常驻请求列表）：`run_tool(tool: string 必填, arguments: object 可选)`；描述引导「调用知识包中提到但未列入工具列表的工具」。
- 执行转发：先查 per-run hidden 池，再查常规工具名集合（宽容转发，模型跑偏也能成功）；两者皆未命中 → 报错并附池内可用工具名清单。
- 转发即直接调 `ToolCallback.call(args, toolContext)`：权限门（PermissionGate）、沙箱、拦截链语义均在回调内部，不受影响。
- 参数宽容：模型漏嵌 `arguments`（真实参数平铺顶层）时，把除 `tool` 外的顶层键整体作为参数转发。
- 展示事件：`ToolEventInterceptor` 照常对 `run_tool` 发 tool.started/tool.result（name=run_tool），前端视图负责解析 `arguments.tool` 显示真实名——worker 事件层零改动。

## 步骤
- [x] 步骤 1：worker 新增桥接工具 `run_tool`（SkillBridgeToolsProvider + AgentBuilder 聚合接入闭包池/常规名集合）+ 单测
    - 状态：已完成（sub_o348 验收通过：SkillBridgeTool.java + SkillBridgeToolTest 14 测试绿 + HiddenToolsTest 3 绿；设计=build() 期闭包捕获定型池快照（方案 a），无条件常驻/自桥接拒绝/ToolContext 透传/REMOVE 时序天然正确）
    - agent：`sub_o348`
    - 依赖：无
    - 验收标准：桥接器常驻进请求工具定义；转发 hidden 池工具执行成功；池未命中报错附可用清单；漏嵌 arguments 时宽容转发；mvn 对应单测全绿
- [x] 步骤 2：worker/plugin-api 移除自动暴露链路
    - 状态：已完成（sub_o34b 验收通过：8 项删除全确认；worker 全量 687/0/0 绿、subagent 9 绿、workflow 212 绿；grep java 零残留；遗留字段宽松读取忽略；连带修 AgentBuilder 构造签名两处测试调用）
    - agent：`sub_o34b`
    - 依赖：步骤 1（同文件 AgentBuilder/AgentRunner，串行防冲突——步骤 1 已完成）
    - 验收标准：SkillToolExposeInterceptor 及其测试、AgentEntity.exposedTools、AgentLedger.recordExposedTools/exposedToolsOf、AgentBuilder 回灌段、AgentRunner 并入段、WorkerBeanConfiguration 注册、AgentContext.exposeTools 全部移除；旧 agents.json 中遗留 exposedTools 字段被忽略不报错；worker 全量 mvn test 全绿
- [x] 步骤 3：SkillAdvisor 引导文案 + skill 文档补全工具签名
    - 状态：已完成（sub_o349 验收通过：SkillAdvisor 文案改 run_tool 桥接引导；plan/skill-creator 去自动暴露表述；agent-dispatch 补 4 工具参数（55 行守 ≤120 钉）；workflow-tools 补 11 工具签名；SkillAdvisorTest/BuiltInSkillPacksTest（hash 重算）/SubAgentPluginTest 断言更新，13+4 测试全绿）
    - agent：`sub_o349`
    - 依赖：步骤 1（工具名/参数形状定稿——已定稿 run_tool）
    - 验收标准：SkillAdvisor「工具说明」改为桥接调用引导；builtin plan/skill-creator 文档同步；agent-dispatch skill.md 补全 run_agent/wait_agents/list_agents/stop_agent 完整参数；workflow-tools skill.md 补全 11 个工具签名；frontmatter tools 字段解析保留；BuiltInSkillPacksTest/SkillAdvisorTest 等断言更新且全绿
- [x] 步骤 4：web 桥接工具专用视图
    - 状态：已完成（sub_o34a 验收通过：RunToolView.tsx + 6 单测，tsc 零错误，vitest 370 全绿；徽标复用全局 .ui-badge--neutral；测试用 .ts 规避 glob 误收——registry 以 import.meta.glob('./*.tsx') 热装载）
    - agent：`sub_o34a`
    - 依赖：步骤 1（工具名/参数形状定稿——已定稿 run_tool）
    - 验收标准：toolViews 新增 run_tool 注册视图——折叠行展示真实工具名（arguments.tool）+ 参数内联预览，展开态展示真实工具名 + 参数 + 结果 + 「经 run_tool 桥接」徽标；运行中态（started 未到 result）正常读秒；聚合层 helpers/messageView 零改动；vitest 全绿
- [x] 步骤 5：架构文档与插件指南同步
    - 状态：已完成（sub_o34c 验收通过：ARCHITECTURE §7.3 桥接器新条目/§7.15/§7.17/§7.20.1 六处；plugin-guide 四文件同步（tools-and-sandbox §1.5 整节改写）；docs grep 零残留、交叉引用一致、无 §14 红线违背）
    - agent：`sub_o34c`
    - 依赖：步骤 1-3 定稿（均已完成）
    - 验收标准：ARCHITECTURE.md §7.3/§7.14/§7.17 自动暴露表述改桥接器机制；plugin-guide（tools-and-sandbox / advisors / builtin-plugins）同步；无 §14 红线违背
- [x] 步骤 6：全量构建验证 + 分批提交
    - 状态：已完成（验证数字来自各步骤硬验收：worker 全量 687/0/0、subagent 9、workflow 212、web vitest 370+tsc 0 错；三批提交 cd6f3e4d（worker 机制改造）/45332f86（web 视图）/5d0a0330（docs 同步），工作区仅剩计划文档不入库）
    - agent：主 Agent
    - 依赖：步骤 1-5
    - 验收标准：worker mvn 全量测试 0 失败；web vitest + tsc 全绿；按「一次一事」分批提交（桥接器 / 移除旧机制 / 前端视图 / 文档），提交信息中文带 feat:/other: 前缀

## 备注
- 步骤 1、2 均改 AgentBuilder/AgentRunner，必须串行；步骤 3、4 互不依赖，可并行。
- `PerCallToolCallingManager` 的 hidden 池解析兜底（模型按文档直调未暴露工具时命中执行）保留——模型不改习惯直调也能成功，展示层 name 即真实工具名，无需特殊处理。
- hidden 池机制本身（createHiddenTools、per-run 池下行）不动；本改造只替换「暴露进请求定义」的可见性通道。
- 旧 agents.json 兼容：读侧移除 exposedToolsOf 后，遗留字段作为未知 JSON 字段自然忽略，无需迁移。
- 回退方案：桥接器为纯增量新增，回退仅需还原前端视图与文档；移除的旧机制可从 git `56bc54ff` 恢复。
