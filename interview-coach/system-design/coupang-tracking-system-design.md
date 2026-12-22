# 包裹全链路实时追踪系统设计（Coupang 系统设计练习）

## 0. 题目与范围

设计 Coupang 的包裹全链路实时追踪系统：包裹从商家发货开始，经过多个物流节点持续产生扫描事件，C 端用户查询当前物流状态和完整时间线，关键节点变化时触发通知，客服和运营可以查询任意包裹并处理异常。

本文范围：追踪域的事件接入、幂等与状态机处理、当前状态与时间线存储、C 端查询、状态变更事件的对外发布、冷数据归档。不包含：订单创建与支付、承运商内部系统、通知渠道的具体发送实现（由 Notification 服务负责）。

设计假设（面试开场先声明）：
1. 承运商已有 webhook 或批量文件上报能力，事件自带承运商侧唯一 eventId
2. 单区域部署起步；多区域扩展在演进章节讨论
3. 用户查询允许秒级最终一致；事件不丢、可重放；同一包裹事件必须有序处理
4. 订单与包裹的关联关系由履约/订单服务在创建包裹时写入追踪域

## 1. 需求

### 1.1 功能需求

| 编号 | 需求 |
| --- | --- |
| FR1 | 接收承运商/仓库的扫描事件，支持单条、批量、文件导入；支持多承运商不同状态码到内部状态枚举的映射 |
| FR2 | 按 trackingId 查询当前状态和最近时间线（分页取完整历史） |
| FR3 | 按 orderId 批量查询订单关联包裹的当前状态（订单列表页用） |
| FR4 | 状态变化时发布内部事件，供通知服务、搜索索引、数仓消费 |
| FR5 | 客服/运营内部查询：任意包裹详情、原始报文、被忽略事件及原因；支持重放补数 |
| FR6 | 异常件识别：长时间无更新、派送失败、退回等，支持告警 |

### 1.2 非功能需求

| 维度 | 目标（假设值） |
| --- | --- |
| 规模 | 2000 万包裹/天；平均 8 个事件/包裹 → 1.6 亿事件/天；平均约 1.85k EPS，大促峰值约 20k EPS（10 倍） |
| 查询 | 峰值 30k QPS，读写比约 95:5；缓存命中率目标 95%+ |
| 延迟 | 接入网关接收到可查询：P99 < 60 秒；查询缓存命中 P99 < 100ms，未命中 P99 < 300ms |
| 一致性 | 同一包裹事件按分区有序处理；重复事件幂等；状态只前进不回退；C 端查询最终一致（秒级） |
| 可用性 | 99.95%；网关返回 202 的事件不能丢 |
| 数据保留 | 在线热数据 60 天；归档数据保留 1 年以上 |
| 可运维 | 全链路 traceId；Kafka lag、处理延迟、失败率、缓存命中率可观测；支持重放和读模型重建 |

### 1.3 明确不做

1. ETA 预测和路径规划（只存储 estimatedDelivery 字段，不在本系统计算）
2. 通知消息的实际发送（本系统只发布 tracking-status-changed 事件）
3. 包裹实际运输和承运商内部调度

## 2. 容量估算

| 项 | 计算 | 结果 |
| --- | --- | --- |
| 事件总量 | 2000 万 × 8 | 1.6 亿/天 |
| 平均事件速率 | 1.6e8 / 86400 | ≈ 1.85k EPS |
| 峰值事件速率 | 平均 × 10 | ≈ 20k EPS |
| Kafka 写入带宽 | 20k EPS × 0.5–1KB | 10–20 MB/s |
| 事件数据日增 | 1.6e8 × 0.5KB | 约 80 GB/天（原始，不含索引与副本） |
| 60 天热数据 | 80GB × 60 × 2（索引/副本余量） | 约 9.6 TB，分 1024 片后单表约 9.4GB |
| Redis 工作集 | 2000 万活跃包裹 × 约 0.5KB（当前状态 + 最近事件摘要） | 约 10–15 GB，Redis Cluster 承载 |
| 查询读压力 | 30k QPS 峰值，95% 命中缓存 | 回源约 1.5k QPS，分摊到分片从库 |
| Kafka 分区 | 20k EPS ÷ 单分区 1–2k EPS 消费能力 | 50 分区（留 2 倍余量） |

## 3. 总体架构

### 3.1 简化架构图

```mermaid
flowchart LR
    Carrier["Carrier / Warehouse<br/>Scan events"]
    GW["API Gateway<br/>Verify + Rate limit"]
    Ingest["Ingest Service"]
    Events[("Kafka<br/>tracking-events<br/>key = trackingId")]
    Processor["Tracking Processor<br/>Dedupe + State machine"]
    DB[("MySQL Shards by trackingId<br/>Event + Status + Outbox")]
    Relay["Outbox Relay / CDC"]
    Changed[("Kafka<br/>tracking-status-changed")]
    Notify["Notification Service<br/>Dedupe + Prefs + Retry"]
    Provider["Push / SMS"]
    Query["Tracking Query Service"]
    Cache[("Redis Cluster<br/>Status + Timeline")]
    ES[("Elasticsearch<br/>CS / Ops search")]
    Archive[("S3 / HDFS<br/>Parquet archive")]
    User["Customer"]
    CS["CS / Ops"]
    DLQ[("DLQ")]

    Carrier -->|"webhook / batch file"| GW
    GW -->|"validate + produce"| Ingest
    Ingest -->|"202 Accepted"| Events
    Events -->|"consume (key ordered)"| Processor
    Processor -->|"local tx: event + status + outbox"| DB
    Processor -.->|"poison message"| DLQ
    DB -->|"scan unsent outbox"| Relay
    Relay -->|"publish"| Changed
    Changed --> Notify
    Notify --> Provider
    Changed --> ES
    Changed --> Archive
    Processor -.->|"invalidate cache"| Cache
    User -->|"GET /tracking/{id}"| Query
    Query -->|"hit"| Cache
    Query -->|"miss / batch"| DB
    CS -->|"internal query / replay"| Query
    CS --> ES
```

读图：
1. 承运商扫描事件经 API Gateway 验签、限流后，由 Ingest Service 写入 Kafka tracking-events，key 为 trackingId，保证同一包裹的事件进入同一分区。
2. Tracking Processor 消费事件：先做幂等去重和状态机判定，再在同一个本地事务里写事件表、条件更新当前状态表、写 outbox。
3. Outbox Relay（轮询 or binlog CDC）把 outbox 中的状态变更事件可靠投递到 Kafka tracking-status-changed。
4. Notification、ES 索引、归档数仓分别消费 tracking-status-changed，互不影响。
5. C 端查询走 Tracking Query Service：先读 Redis，缓存未命中回源 MySQL 分片读模型；批量查询用 MGET。
6. 客服/运营通过内部 API 和 ES 查询任意包裹；重放工具可把事件重新写入 tracking-events。

### 3.2 组件职责

| 组件 | 职责 | 不做的事 |
| --- | --- | --- |
| API Gateway | 验签（承运商）、用户鉴权、限流、参数格式校验 | 不解析业务状态机 |
| Ingest Service | 状态码映射、字段完整性校验、写入 Kafka、返回 202 | 不写数据库、不计算当前状态 |
| Kafka tracking-events | 削峰缓冲、按 trackingId 分区保序、保留 7 天可重放 | 不存最终事实状态 |
| Tracking Processor | 幂等去重、状态机判定、事件表/状态表/outbox 同一本地事务写入、缓存失效 | 不直接对外提供查询 |
| Outbox Relay | 扫描未发送 outbox，发布到 tracking-status-changed，标记已发送 | 不关心事件业务语义 |
| Notification Service | 按 (trackingId, milestone) 去重、查用户偏好和频控、调用推送/短信、重试与 DLQ | 不修改追踪状态 |
| Tracking Query Service | 鉴权（归属校验）、读缓存、批量查询、降级 | 不写事件 |
| MySQL 分片集群 | 事实源：事件表、状态读模型、outbox、订单映射 | 不做跨分片事务 |
| Redis Cluster | 当前状态和时间线缓存、快速幂等过滤 | 不作为事实源 |
| Elasticsearch | 客服/运营多维检索 | 不作为事实源 |
| S3 / HDFS | 超过 60 天的事件归档 | 不参与在线查询主链路 |

## 4. API 设计

### 4.1 通用约定

- 协议：HTTPS + JSON，所有请求和响应 `Content-Type: application/json; charset=utf-8`
- 时间字段统一 ISO-8601 UTC，例如 `2026-12-22T08:30:00Z`
- 路径：对外 `/v1/...`，内部 `/internal/v1/...`
- 鉴权：
  - 承运商 → 平台：mTLS + Header `X-Carrier-Id`、`X-Signature`（对请求体 + `X-Timestamp` 做 HMAC）、`X-Timestamp`；时间戳偏差超过 5 分钟拒绝，防重放
  - C 端用户 → 查询服务：Header `Authorization: Bearer <access_token>`；服务端用 `tracking_status.user_id` 校验包裹归属
  - 内部服务：服务间 token + mTLS
- 幂等：写接口以 `eventId` 为幂等键；重复提交返回成功并标记 `duplicate: true`
- 分页：cursor 分页，不用 offset
- 通用错误响应体（所有非 2xx 响应统一使用）：

```json
{
  "code": "INVALID_STATUS",
  "message": "status 'UNKNOWN_CODE' is not supported for carrier DHL",
  "traceId": "4f1c2a9e-8f3b-4a2d-9c11-6e5d7b2a1f00"
}
```

### 4.2 状态枚举与 rank

| status | rank | 含义 | 是否终态 |
| --- | --- | --- | --- |
| CREATED | 10 | 订单已创建包裹/等待揽收 | 否 |
| PICKED_UP | 20 | 承运商已揽收 | 否 |
| EXPORT_CLEARANCE | 30 | 出口清关中 | 否 |
| IN_TRANSIT | 40 | 运输中 | 否 |
| IMPORT_CLEARANCE | 50 | 进口清关中 | 否 |
| ARRIVED_FACILITY | 60 | 到达本地仓/派送站 | 否 |
| OUT_FOR_DELIVERY | 70 | 派送中 | 否 |
| DELIVERED | 80 | 已签收 | 是 |
| RETURNED | 90 | 已退回 | 是 |
| EXCEPTION / FAILED_ATTEMPT | 无 rank | 异常/派送失败：只追加历史并置 abnormal=1，不改变主状态 rank | 否 |

### 4.3 承运商上报单个事件

`POST /internal/v1/tracking/events`

请求头：

| Header | 必填 | 说明 |
| --- | --- | --- |
| X-Carrier-Id | 是 | 承运商标识，如 DHL |
| X-Timestamp | 是 | 当前 Unix 毫秒时间戳，用于防重放 |
| X-Signature | 是 | HMAC-SHA256(carrierSecret, body + timestamp) |
| X-Request-Id | 否 | 调用方请求追踪 ID |
| Content-Type | 是 | application/json |

请求体示例：

```json
{
  "eventId": "dhl-20261222-000123",
  "trackingId": "1234567890",
  "carrier": "DHL",
  "status": "OUT_FOR_DELIVERY",
  "statusDescription": "Out for delivery",
  "location": {
    "country": "KR",
    "city": "Seoul",
    "facilityId": "GANGNAM-01"
  },
  "eventTime": "2026-12-22T08:30:00Z",
  "sequence": 5,
  "rawPayload": {
    "vendorCode": "OFD",
    "station": "GANGNAM-01"
  }
}
```

请求字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| eventId | string | 是 | 承运商侧唯一幂等键，同一承运商内不重复 |
| trackingId | string | 是 | 包裹追踪号 |
| carrier | string | 是 | 承运商标识，必须与 X-Carrier-Id 一致 |
| status | string | 是 | 承运商状态码，Ingest 会映射为内部枚举；无法映射时拒绝 |
| statusDescription | string | 否 | 展示用描述 |
| location | object | 否 | 包含 country、city、facilityId |
| eventTime | string | 是 | 承运商扫描时间，ISO-8601 UTC |
| sequence | long | 否 | 承运商序号，若有则用于同 rank 事件排序 |
| rawPayload | object | 否 | 承运商原始报文，归档留存 |

响应 202 Accepted（首次接收）：

```json
{
  "eventId": "dhl-20261222-000123",
  "trackingId": "1234567890",
  "accepted": true,
  "duplicate": false,
  "receivedAt": "2026-12-22T08:30:05Z"
}
```

响应 200 OK（重复事件，承运商可停止重试）：

```json
{
  "eventId": "dhl-20261222-000123",
  "trackingId": "1234567890",
  "accepted": true,
  "duplicate": true,
  "receivedAt": "2026-12-22T08:30:05Z"
}
```

错误响应示例（409 幂等冲突）：

```json
{
  "code": "IDEMPOTENCY_CONFLICT",
  "message": "eventId 'dhl-20261222-000123' already exists with different trackingId",
  "traceId": "4f1c2a9e-8f3b-4a2d-9c11-6e5d7b2a1f00"
}
```

错误响应示例（429 限流）：

```json
{
  "code": "RATE_LIMITED",
  "message": "carrier DHL exceeded 2000 requests per second",
  "traceId": "4f1c2a9e-8f3b-4a2d-9c11-6e5d7b2a1f00"
}
```

错误码：400 参数或状态码非法；401/403 验签或鉴权失败；409 同一 eventId 但关键字段（trackingId/status）不一致；429 限流（响应头带 `Retry-After`）；5xx 承运商按指数退避重试。

### 4.4 批量上报

`POST /internal/v1/tracking/events/batch`，单批最多 500 条，鉴权和请求头同 4.3。

请求体示例：

```json
{
  "events": [
    {
      "eventId": "dhl-20261222-000124",
      "trackingId": "1234567890",
      "carrier": "DHL",
      "status": "IN_TRANSIT",
      "statusDescription": "Departed from Seoul hub",
      "location": {
        "country": "KR",
        "city": "Seoul",
        "facilityId": "SEOUL-HUB"
      },
      "eventTime": "2026-12-22T06:10:00Z",
      "sequence": 4
    },
    {
      "eventId": "dhl-20261222-000125",
      "trackingId": "1234567891",
      "carrier": "DHL",
      "status": "PICKED_UP",
      "location": {
        "country": "KR",
        "city": "Busan",
        "facilityId": "BUSAN-01"
      },
      "eventTime": "2026-12-22T06:12:00Z",
      "sequence": 1
    }
  ]
}
```

响应 202 Accepted：

```json
{
  "results": [
    {
      "eventId": "dhl-20261222-000124",
      "result": "ACCEPTED"
    },
    {
      "eventId": "dhl-20261222-000125",
      "result": "REJECTED",
      "error": "INVALID_STATUS"
    }
  ],
  "acceptedCount": 1,
  "duplicateCount": 0,
  "rejectedCount": 1
}
```

批量接口按单条独立处理，部分失败不影响其余事件。

### 4.5 查询单个包裹当前状态和时间线

`GET /v1/tracking/{trackingId}?include=timeline&limit=20`

请求头：`Authorization: Bearer <access_token>`

查询参数：

| 参数 | 类型 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- | --- |
| include | string | 否 | timeline | 是否返回 events，取值 timeline 或空 |
| limit | int | 否 | 20 | events 最大条数，范围 1–100 |

响应 200 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| trackingId | string | 包裹追踪号 |
| orderId | string | 关联订单号 |
| carrier | string | 承运商 |
| currentStatus | string | 当前状态枚举 |
| statusDescription | string | 当前状态描述 |
| statusRank | int | 当前状态 rank |
| lastEventTime | string | 当前状态对应的最新事件时间 |
| updatedAt | string | 读模型最后更新时间 |
| estimatedDelivery | string 或 null | 预计送达日期 |
| abnormal | boolean | 是否异常件 |
| events | array | 时间线，按 eventTime 倒序，最多 limit 条 |
| nextCursor | string 或 null | 还有更多历史时返回 |

响应 200 示例：

```json
{
  "trackingId": "1234567890",
  "orderId": "ORD-20261220001",
  "carrier": "DHL",
  "currentStatus": "IN_TRANSIT",
  "statusDescription": "In transit",
  "statusRank": 40,
  "lastEventTime": "2026-12-22T08:30:00Z",
  "updatedAt": "2026-12-22T08:30:07Z",
  "estimatedDelivery": "2026-12-23",
  "abnormal": false,
  "events": [
    {
      "eventId": "dhl-20261222-000123",
      "status": "IN_TRANSIT",
      "description": "Departed from Seoul hub",
      "location": {
        "country": "KR",
        "city": "Seoul",
        "facilityId": "SEOUL-HUB"
      },
      "eventTime": "2026-12-22T06:10:00Z",
      "receivedAt": "2026-12-22T06:10:04Z"
    }
  ],
  "nextCursor": "eyJldmVudFRpbWUiOiIyMDI2LTEyLTIyVDA2OjEwOjAwWiIsImV2ZW50SWQiOiJkaGwtMjAyNjEyMjItMDAwMTIzIn0"
}
```

错误响应示例（404）：

```json
{
  "code": "NOT_FOUND",
  "message": "trackingId '1234567890' not found",
  "traceId": "4f1c2a9e-8f3b-4a2d-9c11-6e5d7b2a1f00"
}
```

错误：403 非当前用户订单的包裹；404 不存在；429 限流。

### 4.6 时间线分页

`GET /v1/tracking/{trackingId}/events?limit=20&cursor={nextCursor}`

查询参数：

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| limit | int | 否 | 默认 20，最大 100 |
| cursor | string | 否 | 上一页返回的 nextCursor |

响应 200 示例：

```json
{
  "events": [
    {
      "eventId": "dhl-20261222-000123",
      "status": "IN_TRANSIT",
      "description": "Departed from Seoul hub",
      "location": {
        "country": "KR",
        "city": "Seoul",
        "facilityId": "SEOUL-HUB"
      },
      "eventTime": "2026-12-22T06:10:00Z",
      "receivedAt": "2026-12-22T06:10:04Z"
    }
  ],
  "nextCursor": "eyJldmVudFRpbWUiOiIyMDI2LTEyLTIyVDA2OjEwOjAwWiIsImV2ZW50SWQiOiJkaGwtMjAyNjEyMjItMDAwMTIzIn0",
  "hasMore": true
}
```

排序规则：eventTime 倒序；同一时间用 eventId 字典序作为 tie-breaker，游标里同时保存 eventTime + eventId。

### 4.7 批量查询当前状态（订单列表页）

`POST /v1/tracking/batch`，最多 100 个 trackingId，不返回时间线。

请求头：`Authorization: Bearer <access_token>`

请求体示例：

```json
{
  "trackingIds": [
    "1234567890",
    "9876543210"
  ]
}
```

响应 200 示例：

```json
{
  "items": {
    "1234567890": {
      "currentStatus": "IN_TRANSIT",
      "statusDescription": "In transit",
      "lastEventTime": "2026-12-22T08:30:00Z",
      "updatedAt": "2026-12-22T08:30:07Z",
      "abnormal": false
    }
  },
  "notFound": [
    "9876543210"
  ]
}
```

服务端先 MGET Redis，未命中的 trackingId 批量回源读模型；不属于当前用户的 trackingId 也放入 notFound，避免泄露存在性。

### 4.8 通知订阅（可选）

`POST /v1/tracking/{trackingId}/subscriptions`

请求体示例：

```json
{
  "channel": "PUSH",
  "milestones": [
    "OUT_FOR_DELIVERY",
    "DELIVERED"
  ]
}
```

响应 201 Created：

```json
{
  "subscriptionId": "sub-001",
  "trackingId": "1234567890",
  "channel": "PUSH",
  "milestones": [
    "OUT_FOR_DELIVERY",
    "DELIVERED"
  ],
  "status": "ACTIVE"
}
```

取消订阅：`DELETE /v1/tracking/{trackingId}/subscriptions/{subscriptionId}`，响应 204 No Content，无响应体。

### 4.9 内部查询与重放

`GET /internal/v1/tracking/{trackingId}?includeRaw=true`

响应 200 示例：

```json
{
  "trackingId": "1234567890",
  "orderId": "ORD-20261220001",
  "carrier": "DHL",
  "currentStatus": "IN_TRANSIT",
  "statusRank": 40,
  "abnormal": false,
  "rawEvents": [
    {
      "eventId": "dhl-20261222-000123",
      "status": "IN_TRANSIT",
      "statusRank": 40,
      "eventTime": "2026-12-22T06:10:00Z",
      "receivedAt": "2026-12-22T06:10:04Z",
      "rawPayload": {
        "vendorCode": "OFD",
        "station": "GANGNAM-01"
      }
    }
  ],
  "ignoredEvents": [
    {
      "eventId": "dhl-20261222-000100",
      "status": "PICKED_UP",
      "statusRank": 20,
      "reason": "STALE_RANK",
      "receivedAt": "2026-12-22T06:20:00Z"
    }
  ]
}
```

`POST /internal/v1/tracking/{trackingId}/replay`

请求体示例（按时间范围重放）：

```json
{
  "fromEventTime": "2026-12-21T00:00:00Z",
  "toEventTime": "2026-12-21T23:59:59Z"
}
```

请求体示例（按 eventId 重放）：

```json
{
  "eventIds": [
    "dhl-20261222-000123",
    "dhl-20261222-000124"
  ]
}
```

响应 202 Accepted：

```json
{
  "replayId": "rp-001",
  "trackingId": "1234567890",
  "status": "ACCEPTED"
}
```

查询重放进度：`GET /internal/v1/replays/{replayId}`

```json
{
  "replayId": "rp-001",
  "status": "COMPLETED",
  "replayedCount": 2,
  "failedCount": 0,
  "startedAt": "2026-12-22T09:00:00Z",
  "finishedAt": "2026-12-22T09:00:03Z"
}
```

### 4.10 错误码

| HTTP | code | 说明 |
| --- | --- | --- |
| 400 | INVALID_ARGUMENT | 参数缺失或格式非法 |
| 400 | INVALID_STATUS | 承运商状态码无法映射 |
| 401 | UNAUTHENTICATED | 签名或 token 无效 |
| 403 | FORBIDDEN | 无权访问该包裹 |
| 404 | NOT_FOUND | 包裹不存在 |
| 409 | IDEMPOTENCY_CONFLICT | eventId 相同但关键内容不一致 |
| 429 | RATE_LIMITED | 触发限流，带 Retry-After 响应头 |
| 503 | DEPENDENCY_UNAVAILABLE | 依赖不可用，可重试 |

## 5. 数据模型与存储

### 5.1 存储选型

| 数据 | 存储 | 理由 |
| --- | --- | --- |
| 原始事件 | MySQL 分片（tracking_event） | 团队栈成熟，事务方便，二级索引灵活；按 tracking_id 分片 |
| 当前状态读模型 | MySQL 分片（tracking_status） | 与事件同分片，同一本地事务更新；查询按主键 |
| Outbox | MySQL 分片（tracking_outbox） | 和业务更新同事务，保证改库与发消息一致 |
| 事件流缓冲 | Kafka tracking-events | 削峰、按 key 有序、可重放 |
| 状态变更事件 | Kafka tracking-status-changed | 多下游解耦 |
| 热读缓存 | Redis Cluster | 低延迟、批量 MGET |
| 检索 | Elasticsearch | 客服多条件查询，非事实源 |
| 冷归档 | S3 / HDFS Parquet → Hive/数仓 | 成本低，按日期分区 |

备选方案：事件表和状态读模型可以用 Cassandra/DynamoDB（partition key = tracking_id，clustering key = event_time），写扩展性更好；代价是二级索引弱、事务弱、去重和 outbox 要自己设计。在 MySQL 团队中选 MySQL 分片 + 冷热分离。

### 5.2 表结构（MySQL，均按 tracking_id 哈希分片）

分片方案：hash(tracking_id) % 1024 → 16 个库 × 64 张表；同一包裹的事件、状态、outbox 物理同分片，允许本地事务。

#### tracking_event（append-only 事实表）

```sql
CREATE TABLE tracking_event (
  tracking_id    VARCHAR(64)  NOT NULL,
  event_id       VARCHAR(128) NOT NULL,
  event_time     DATETIME(3)  NOT NULL,
  received_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  carrier        VARCHAR(32)  NOT NULL,
  status         VARCHAR(32)  NOT NULL,
  status_rank    TINYINT      NOT NULL,
  description    VARCHAR(255),
  location_json  JSON,
  sequence_no    BIGINT,
  raw_payload    JSON,
  PRIMARY KEY (tracking_id, event_time, event_id),
  UNIQUE KEY uk_event (tracking_id, event_id)
);
```

- 查询模式：按 tracking_id 取时间线（主键范围扫描/倒序），按 (tracking_id, event_id) 幂等插入（唯一键冲突即重复）
- raw_payload 可选只保留 7 天或直接进对象存储（大字段单独处理）
- 保留 60 天后归档删除

#### tracking_status（当前状态读模型）

```sql
CREATE TABLE tracking_status (
  tracking_id        VARCHAR(64)  PRIMARY KEY,
  order_id           VARCHAR(64)  NOT NULL,
  user_id            BIGINT       NOT NULL,
  carrier            VARCHAR(32)  NOT NULL,
  current_status     VARCHAR(32)  NOT NULL,
  status_rank        TINYINT      NOT NULL,
  status_desc        VARCHAR(255),
  last_event_time    DATETIME(3),
  location_json      JSON,
  estimated_delivery DATE,
  abnormal           TINYINT      NOT NULL DEFAULT 0,
  version            BIGINT       NOT NULL DEFAULT 0,
  updated_at         DATETIME(3)  NOT NULL
);
```

- user_id 冗余用于 C 端归属校验，避免查订单库
- 条件更新防乱序覆盖：UPDATE tracking_status SET current_status=?, status_rank=?, ..., version=version+1, updated_at=? WHERE tracking_id=? AND status_rank < ? AND current_status NOT IN ('DELIVERED','RETURNED')

#### order_tracking（订单与包裹映射）

```sql
CREATE TABLE order_tracking (
  order_id    VARCHAR(64) NOT NULL,
  tracking_id VARCHAR(64) NOT NULL,
  user_id     BIGINT      NOT NULL,
  created_at  DATETIME(3) NOT NULL,
  PRIMARY KEY (order_id, tracking_id),
  UNIQUE KEY uk_tracking (tracking_id),
  KEY idx_user (user_id)
);
```

按 order_id 分片，支持“一个订单多个包裹”的列表批量查询；唯一键 uk_tracking 支持按 tracking_id 找 order_id。

#### tracking_outbox（事务 outbox）

```sql
CREATE TABLE tracking_outbox (
  id          BIGINT      PRIMARY KEY AUTO_INCREMENT,
  tracking_id VARCHAR(64) NOT NULL,
  event_id    VARCHAR(128) NOT NULL,
  payload     JSON        NOT NULL,
  status      TINYINT     NOT NULL DEFAULT 0, -- 0 待发 1 已发 2 失败
  retry_count INT         NOT NULL DEFAULT 0,
  created_at  DATETIME(3) NOT NULL,
  sent_at     DATETIME(3),
  UNIQUE KEY uk_outbox_event (tracking_id, event_id),
  KEY idx_status_id (status, id)
);
```

Relay 每次按 (status=0, id > lastId) 批量取 100 条发布 Kafka，成功后更新 status=1；失败保留并重试。7 天后清理已发送记录。

### 5.3 Kafka 主题

| Topic | key | 分区 | 副本 | 保留 | 生产者配置 | 消费者 |
| --- | --- | --- | --- | --- | --- | --- |
| tracking-events | trackingId | 50 | 3（min.insync=2） | 7 天 | acks=all，幂等，重试，lz4 压缩 | Tracking Processor（消费组，50 并发） |
| tracking-status-changed | trackingId | 30 | 3（min.insync=2） | 7 天 | Outbox Relay，acks=all | Notification、Index、Archive |
| tracking-events-dlq | trackingId | 10 | 3 | 14 天 | Processor 失败转移 | 人工/补数工具 |

分区数说明：峰值 20k EPS，单分区消费 1–2k EPS，50 分区留约 2 倍余量；分区数提前规划，避免中途扩分区改变 key 路由造成乱序。

### 5.4 Redis 键设计

| Key 模式 | 类型 | 内容 | TTL | 写入/失效 |
| --- | --- | --- | --- | --- |
| tracking:status:{trackingId} | String(JSON) | 当前状态（同 4.5 响应核心字段，不含 events） | 1 小时 + 随机 0–300 秒 | 读未命中回填；Processor 提交事务后删除；TTL 兜底 |
| tracking:timeline:{trackingId} | String(JSON) 或 ZSet | 最近 20 条事件 | 30 分钟 | 同上，新事件到达后删除 |
| tracking:dedupe:{trackingId}:{eventId} | String | SETNX 幂等快速过滤 | 7 天 | Processor 消费时 SETNX，失败则跳过，DB 唯一键兜底 |
| 批量查询 | MGET | tracking:status:* | — | Query Service 使用 pipeline/MGET |

Redis 不可用时：查询服务降级直接读从库 + 本地缓存（Caffeine，TTL 5 秒）+ 限流保护；Processor 幂等退回 DB 唯一键，不影响正确性。

### 5.5 归档与检索

- 超过 60 天的 tracking_event 由归档任务按天导出到 S3/HDFS Parquet（分区 dt=YYYY-MM-DD），同步到 Hive/数仓后从 MySQL 删除
- Elasticsearch 只索引客服/运营需要的字段（trackingId、orderId、userId 脱敏、status、abnormal、updatedAt），由 tracking-status-changed 消费同步，允许秒级延迟

## 6. 核心流程

### 6.1 写入链路

1. 承运商调用 POST /internal/v1/tracking/events；Gateway 验签、限流、校验字段
2. Ingest Service 把承运商状态码映射为内部枚举，组装消息投递 Kafka tracking-events（key=trackingId，acks=all 确认后返回 202）
3. Tracking Processor 拉取消息（手动提交 offset）：
   a. 幂等检查：Redis SETNX tracking:dedupe:{trackingId}:{eventId}（若已存在直接提交 offset，跳过）；DB 唯一键 uk_event 兜底
   b. 在本地事务开始时 SELECT tracking_status WHERE tracking_id = ?（同一分片）
   c. 状态机计算新状态（见 6.2）
   d. 插入 tracking_event（唯一键冲突表示重复 → 回滚并提交 offset）
   e. 根据状态机结果条件更新 tracking_status（未变化则不更新）
   f. 若为已接受的状态变化（含 abnormal 首次置位），插入 tracking_outbox 一条事件
   g. 提交本地事务；提交成功后删除 Redis tracking:status:{id}、tracking:timeline:{id}，最后手动提交 Kafka offset
4. 异常与重试：数据库或 Redis 临时失败不提交 offset，Kafka 重投；反序列化失败/字段非法等毒消息发送 tracking-events-dlq 后提交 offset
5. Outbox Relay 每 100ms 扫描 status=0 的 outbox 记录，发布到 tracking-status-changed（key=trackingId），成功后标记 status=1；失败按退避重试

### 6.2 状态机与乱序处理

判定函数 apply(currentStatus, currentRank, event) 规则按顺序：

1. 若 currentStatus 是终态（DELIVERED、RETURNED）：只把事件追加进 tracking_event 历史，不更新 tracking_status、不发状态变更事件
2. 否则若 event.status == RETURNED：currentStatus=RETURNED，status_rank=90，进入终态，发事件
3. 否则若 event.status ∈ {EXCEPTION, FAILED_ATTEMPT}：不改变 currentStatus 和 status_rank；abnormal 置 1；更新 status_desc 为异常描述；追加历史；如果是 abnormal 从 0 变 1 则发状态变更事件
4. 否则若 event.status_rank > currentRank：更新 currentStatus 和 status_rank；若 event.status == DELIVERED 则 abnormal 清 0 并进入终态；发状态变更事件
5. 否则（event.status_rank <= currentRank，包括相同 rank 的重复扫描）：只追加历史；若 eventTime 晚于 last_event_time，可更新 last_event_time；不改状态、不发事件

字段取值规则：
- 历史时间线按 eventTime 倒序展示；eventTime 来自承运商，可能有时钟偏差和时区问题；receivedAt 由服务端生成，用于排查和计算处理延迟
- 同一包裹同一时刻乱序到达时，由上述 rank 规则保证不回退、不跳步；终态不可逆
- 幂等由 (tracking_id, event_id) 唯一键保证，与状态机无关

### 6.3 查询链路与缓存一致性

1. GET /v1/tracking/{trackingId}：Query Service 读 Redis tracking:status:{id} 和 tracking:timeline:{id}
2. 命中则校验 Redis 中 user_id 与当前登录用户一致后返回
3. 未命中：读 MySQL 从库 tracking_status（主键查询）+ tracking_event 最近 N 条，回填 Redis（TTL 见 5.4），返回
4. 批量查询：MGET 所有 trackingId，未命中的按 trackingId 分组批量查从库
5. 一致性：Processor 先提交 DB 事务再删 Redis，因此最坏情况是短暂读到旧值（删之前的缓存）；TTL 兜底；更新顺序保证缓存不会被“回填旧值”（回填读的是已提交的新版本）
6. 降级：Redis 超时/故障时读从库 + 本地短 TTL 缓存 + 限流；Redis 恢复后流量按比例放回（预热可选）
7. 读延迟：复制延迟一般几十毫秒；用户查询最终一致可接受；关键操作（如客服工单）可强制读主

### 6.4 通知链路

1. Notification 消费 tracking-status-changed，事件字段：trackingId、orderId、userId、eventId、status、milestone、eventTime
2. 去重：唯一键 (trackingId, milestone)，比如 DELIVERED 只通知一次
3. 查用户通知偏好、免打扰时段、频控规则；不满足则丢弃并记录
4. 调用 Push/SMS 供应商；失败指数退避重试（1m、5m、30m），超过 5 次进 DLQ
5. 通知结果落表，便于排查；通知失败不影响追踪主链路

### 6.5 异常件与对账

1. 定时任务扫描 abnormal=1、或状态长时间未更新（如 OUT_FOR_DELIVERY 超过 72 小时）的包裹 → 告警运营
2. 承运商对账：每天拉取承运商扫描清单与 tracking_event 对比（按 trackingId + eventId），差异补录或告警；防止 Kafka/处理链路丢事件
3. 读模型重建：从 tracking_event 按 trackingId 重放，重算 tracking_status；重建接口走内部 replay API

## 7. 可靠性与故障处理

| 故障场景 | 影响 | 处理 |
| --- | --- | --- |
| 承运商重复上报/重试风暴 | 重复事件 | eventId 幂等；Gateway 按承运商限流；重复事件返回 200 |
| 事件乱序/迟到 | 状态被回退风险 | status_rank 前进规则；终态不可逆；迟到事件只进历史 |
| 事件字段非法/承运商新状态码 | 消息无法处理 | Ingest 映射失败直接 400；Processor 毒消息进 DLQ，告警后补映射重放 |
| Kafka 分区不可用或 broker 故障 | 写入失败 | RF=3、min.insync=2；Ingest 重试，失败返回 5xx 让承运商重试；分区不可写时宁可失败不丢 |
| Processor 崩溃/rebalance | 重复消费 | 处理成功才提交 offset；幂等保证重复不出错 |
| MySQL 分片主库故障 | 写入暂停 | 分片主从自动切换；切换期间消息留在 Kafka 等待；重试 |
| 读从库延迟或故障 | 查询读到旧数据/失败 | 一致性要求高的读主；批量查询降级；用户侧最终一致可接受 |
| Redis 故障 | 查询回源压力大 | 降级读从库 + 本地缓存 + 限流；Processor 幂等退回 DB 唯一键 |
| Outbox Relay 延迟或重启 | 通知/下游延迟 | Relay 可重试、可重复投递（下游幂等）；监控 outbox 积压 |
| Notification 下游慢 | 通知延迟 | 独立消费组与 topic 隔离，不阻塞追踪；重试 + DLQ |
| 数据丢失 | 漏事件 | Kafka 保留 7 天可重放；归档快照；承运商对账兜底 |

投递语义总结：
- 承运商 → Kafka：生产端开启幂等和重试，acks=all；Ingest 只有收到 Kafka 确认才返回 202，承运商超时可安全重试
- Kafka → Processor → MySQL：at-least-once + 唯一键幂等，效果恰好一次
- MySQL → Kafka：本地事务 + Outbox，至少一次 + 下游幂等

## 8. 可观测性与运维

| 指标 | 说明 | 告警建议 |
| --- | --- | --- |
| ingest_qps / ingest_reject_rate | 网关接收与拒绝率 | 拒绝率突增告警 |
| kafka_consumer_lag | tracking-events 各分区 lag | 持续 > 10000 或 > 5 分钟告警 |
| process_latency_p99 | receivedAt → updatedAt | P99 > 60s 告警 |
| dedupe_hit_ratio | 重复事件比例 | 突增说明承运商重试异常 |
| state_machine_reject_ratio | 乱序/回退事件比例 | 突增说明承运商乱序严重 |
| dlq_count | 死信数量 | > 0 告警 |
| db_latency / slow_query | 分片写放大和慢查询 | P99 超阈值告警 |
| cache_hit_ratio | Redis 命中率 | < 90% 告警 |
| outbox_pending | 未发送 outbox 数量与最老记录年龄 | 最老 > 30s 告警 |
| notify_success_rate | 通知送达成功率 | 低于阈值告警 |

- 全链路 traceId：Gateway 生成，写入 Kafka header、日志、DB 记录，便于串联排查
- 发布：无状态服务灰度发布；DB 变更走 expand-contract（加字段/索引在线 DDL，双写，灰度读，删旧）
- 压测：大促前按 2 倍峰值压测 Processor、DB 分片写入、Redis 查询

## 9. 扩展与演进

1. 流量涨 10 倍：提前规划 Kafka 分区（如 200）；Processor 批量写库（100 条/批，降低分片 IOPS）；读路径靠本地缓存 + Redis Cluster 扩容；MySQL 按 hash 分片平滑扩到 2048 片需停写迁移或双写迁移（规划期用一致性哈希减少迁移量）
2. 多区域：按用户/订单归属区域部署独立集群（数据驻留），trackingId 前缀标识区域；跨区查询按 trackingId 路由
3. 增加下游：新增消费组消费 tracking-status-changed 即可，无需改主链路
4. 与订单域解耦：订单/履约服务通过创建包裹事件写入 order_tracking 和初始 tracking_status；订单列表页查询调用 POST /v1/tracking/batch
5. ES 与数仓：从状态变更事件同步，后续增加按手机号检索、异常件看板等

## 10. 取舍与面试问答

Q1. 为什么接入层先写 Kafka，不在网关里同步写库？
A：写入峰值 20k EPS 且上游会突发重试；Kafka 削峰、解耦、可重放。网关返回 202 后由消费端匀速处理，DB 不被突发打垮；代价是查询有秒级延迟，用户可接受。

Q2. 为什么事件表和状态表要分开？为什么用 CQRS？
A：事件是 append-only、按包裹查历史；当前状态一行一包裹、按主键查。读写模型分离后各自选择索引和存储；读模型可由事件重放重建。状态表和事件表在同一分片，Processor 可在同一本地事务更新，不需要分布式事务。

Q3. 为什么按 trackingId 做 Kafka key 和分片键？
A：同一个包裹的事件必须有序处理（状态机依赖顺序），按 trackingId 分区保证同包裹进同分区；不同包裹天然并行；包裹之间无共享状态，分片均匀。热点包裹概率低，异常情况可监控倾斜。

Q4. 为什么需要 Outbox？直接在 Processor 里写完库再发 Kafka 不行吗？
A：写库和发 Kafka 是两个系统，存在双写不一致：改库成功、发 Kafka 失败或进程崩溃会丢状态变更事件；先发 Kafka 再改库可能发出不存在的事件。Outbox 把“改库 + 记待发事件”放同一本地事务，Relay 可靠投递，至少一次 + 下游按 (trackingId, milestone) 去重。

Q5. 事件乱序到达时状态怎么保证正确？
A：状态机只允许 status_rank 前进，终态不可逆；低 rank 或迟到事件只追加历史不回退当前状态；异常状态用独立 abnormal 标记不改变主进度；事件时间和接收时间都记录，但对状态判定以 rank 规则为主，避免承运商时钟不准导致误判。

Q6. 为什么重复事件不会重复处理？Kafka 不是至少一次吗？
A：at-least-once + 幂等 = 效果恰好一次。Redis SETNX 做快速过滤，DB 唯一键 (tracking_id, event_id) 做最终保证；重复消息发现冲突后直接提交 offset；状态更新使用条件更新，天然幂等。

Q7. 为什么读路径要用 Redis，怎么处理缓存和 DB 一致性？
A：读多写少（30k QPS 峰值），缓存把 95% 读挡在数据库之前。Processor 先提交 DB 事务再删缓存，读未命中再从库回填，TTL 兜底，保证最终一致；Redis 不可用时降级读从库 + 本地缓存，不依赖 Redis 保证正确性。

Q8. 消息丢了怎么办？系统怎么发现？
A：Kafka 保留 7 天支持重放；事件表是事实源，可重建读模型；与承运商每天对账扫描清单（trackingId + eventId）发现缺失；DLQ 告警人工处理。

Q9. 为什么选 MySQL 分片而不是 Cassandra？
A：MySQL 团队成熟、事务方便（事件表 + 状态表 + outbox 同分片本地事务）；单分片数据量 60 天约 9GB 可控。Cassandra 写扩展性更好，但事务、二级索引弱，去重和 outbox 需额外设计。按团队栈和规模选择，并说清取舍。

Q10. 10 倍流量或者分片不够了怎么办？
A：Kafka 分区提前留余量，不中途扩；消费端批量写；读路径扩 Redis Cluster 和从库；MySQL 扩容采用一致性哈希或双写迁移（历史数据搬运 + 灰度切读）；冷数据更早归档。

## 11. 总结（30 秒）

“接入网关验签和限流后把扫描事件写 Kafka，key=trackingId 分区保序；Processor 消费做幂等去重和状态机判定，一个本地事务里写 append-only 事件表、条件更新当前状态读模型、写 outbox；Outbox Relay 发布状态变更事件给通知、ES、归档消费；C 端查询走 Redis 缓存，未命中回源 MySQL 分片从库；数据 60 天在线、更久归档 S3/HDFS；乱序用 rank 规则处理，丢失靠 Kafka 重放和承运商对账兜底。”
