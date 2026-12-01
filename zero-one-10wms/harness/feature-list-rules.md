# feature_list.json 外置规则文本

> 体积门禁（`init.sh --quick`，上限 30720 字节）迫使文档性长文本离开 JSON。
> 这里是 `feature_list.json` 里 `rules.priority_rule` 与 `_template` 的**原文**，
> 它们描述约定而非机器读取的字段；新增条目时照 `_template` 的形状即可。

## priority_rule

priority 为唯一连续执行序号，数值小者先做；features 数组按 id 升序排列，排序键是 priority。已 passing 的条目保留历史序号，不参与未完成项排序。2026-11-24 起异常巡检前置项 F-014 与实现项 F-015 排在传统功能队列之前；F-002/F-003/F-004 后移为 13/14/15。

## _template

```json
{
  "id": "F-XXX",
  "priority": 99,
  "area": "",
  "title": "",
  "user_visible_behavior": "",
  "status": "not_started",
  "verification_level": "not_started",
  "evidence": [
    "harness/evidence/F-XXX.md"
  ],
  "evidence_file": "harness/evidence/F-XXX.md"
}
```

## source_of_truth

- zero-one-10wms/documents/01、项目计划/版本计划.emmx
- 父仓库《差距分析与补齐规划》报告
- zero-one-10wms/documents/07、AI-Agent化/技术选型ADR.md
- zero-one-10wms/documents/07、AI-Agent化/工具清单.md
- zero-one-10wms/PROGRESS.md
- zero-one-10wms/.workbuddy-ai/memory/MEMORY.md
