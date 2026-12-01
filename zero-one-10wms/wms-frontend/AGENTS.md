# wms-frontend 局部规则

> 只在本目录内工作时读本文件。跨栈契约、状态机与流程见 `../AGENTS.md`、`../architecture.md`、`../process.md`。

## 目录地图

| 路径 | 职责 |
|---|---|
| `src/apis/` | **所有** HTTP 封装，按业务域分目录（38 个域目录） |
| `src/views/` | 页面；文件路由 + `definePage` 生成路由与菜单 |
| `src/components/` `src/composables/` `src/stores/` `src/routers/` | 通用组件、组合式逻辑、Pinia 状态、路由 |
| `src/views/ware-config/composables/use-dict-page.ts` + `src/views/ware-config/components/DictPage.vue` | 字典页工厂 |
| `src/tests/` | vitest 用例 |

## 标准命令

```bash
cd wms-frontend
corepack pnpm install --frozen-lockfile   # 首次或依赖变更
corepack pnpm build                       # vite build --mode production
corepack pnpm lint                        # 定向 lint
corepack pnpm exec vitest run             # 单次跑测试（不带 --watch）
```

```bash
cd zero-one-10wms
./init.sh --frontend     # 生产构建
```

- 包管理器固定 `pnpm@9.5.0`（`packageManager` 字段）；本机 `pnpm` 不在 PATH 时用 `corepack pnpm`。
- **禁止 `npm install` / `yarn`**（`notuse-preinstall` 钩子会拦）。
- lint **定向跑**：存量告警先记录并评估，**不顺手全仓重构**，不删规则制造通过。

## 本栈硬约束

1. **只经 `src/apis/` 访问后端**，页面不直接拼接后端地址。
2. **新增页面不需要手写路由 SQL**：文件路由 + `definePage` 自动生成路由与菜单（现约 172 个文件使用 `definePage`）。
3. **字典页走工厂**：`use-dict-page.ts` + `DictPage.vue`，接口集中在 `apis/ware-config/index.js`；不要为新字典页另起一套表单/表格骨架。
4. **分页与导出**：`cleanParams` 去空值 → `requestList` 统一成功/失败回调；导出用 `requestBlob` + `saveBlob`，**导出接口必须兼容 201 状态码**。
5. **后端成功码不一致**：Java 是 `10000`，C++ `JsonVO` 是 `0`；`src/apis/` 适配层要兼容两者，页面层不感知差异。
6. **分页字段契约**：`pageIndex / pageSize / total / pages / rows`，与 Java/C++ 一致；后端 DTO 字段集合有契约测试锁定，改后端 DTO 必须同步本栈。
7. **权限**：前端隐藏按钮不等于鉴权；`/zc-check/**` 等敏感路径的真实边界在网关与 `@ResourcePermission`，前端只做体验层。

## 验证与证据

| 层 | 手段 | 允许标签 |
|---|---|---|
| 静态 | `corepack pnpm build` | `static_pass` |
| 行为 | vitest（当前全量基线 **105 passed / 10 failed**，10 个失败与开工前基线逐条相同，均依赖真实 HTTP） | `unit_pass` |
| 系统 | 浏览器端到端关键路径 | `e2e_pass` |

- **失败数不得上升**：跑测试前先记录基线；新增失败必须修，不得删用例或放宽断言。
- 涉及资金、库存过账、权限边界的改动必须有浏览器端到端证据，否则只能记 `runtime_unverified` / `blocked`。
- 证据写入 `../feature_list.json` 的 `evidence`（正文已外置到 `../harness/evidence/<ID>.md`），摘要写 `../PROGRESS.md`。
