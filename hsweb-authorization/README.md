# 授权认证模块
用于整个系统的授权认证管理

# 目录介绍
1. [hsweb-authorization-api](hsweb-authorization-api):权限控制API
3. [hsweb-authorization-basic](hsweb-authorization-basic):权限控制基础实现

## Redis 用户令牌索引

`RedisUserTokenManager` 使用带独立 TTL 的 `user-token:{token}` Hash 保存令牌，
`user-token-user:{userId}` Set 是最终一致的用户索引，不能作为令牌有效性的唯一依据。
永久令牌和仍存在的锁定、下线记录继续保留索引；整个 Set 不使用单个令牌的 TTL。

按用户查询、批量操作和定期清理共享相同的成员快照。单用户最多 128 项时，由脚本校验大小并读取全部不同成员。超过 128 项时，使用 `SUNIONSTORE` 将该用户索引复制到同槽的独立 Key，再用 `SPOP` 每次读取最多 128 项。临时副本在完成、异常和取消时释放，另设 5 分钟 TTL。每批校验实际数量，副本提前消失时报告失败。大集合查询需要写临时 Key 的权限及容纳副本的空间。
查询只返回 Hash 中仍归属该用户的令牌，不删除或补写原索引。批量退出和状态变更只处理操作开始时已签发、仍匹配本次读取身份的令牌。退出后逐项移除并复查归属，保留并发新增的会话。跨节点应保持时钟同步。
新签发的 Hash 包含内部字段 `sessionRevision`，区分同毫秒重签。状态更新、退出和续期在令牌 Hash 上校验身份、签发时间和签发标识。旧 Hash 无此字段时沿用原身份信息校验。令牌详情和用户索引不要求同槽。

宿主应周期调用 `checkExpiredToken()` 回收自然过期、
缺少必要字段或归属错误的索引；该方法不依赖本地缓存、不直接删除令牌 Hash，也不发布主动退出事件。
扫描允许重复，清理可重试；并发签发与索引维护不构成跨 key 事务。

批量续期在同一 Hash 上原子校验身份、签发时间和闲置超时快照，再更新访问时间、TTL；
延迟续期既不重建已删除的记录，也不覆盖同 Token 重签后的新会话。签发事件调整有效期时，
返回对象、本地缓存和 Redis 使用一致的闲置超时；重签为永久 Token 时移除旧 TTL。
该管理器拥有的后台订阅由 `close()` 取消，Redis 连接由宿主管理；手动创建的实例也应在停止时关闭。

## OAuth2 令牌管理器装配

`RedisAccessTokenManager` 通过 `(ReactiveRedisOperations<String, RedisAccessToken>, UserTokenManager)`
显式注入依赖，用户会话操作复用应用配置的 `UserTokenManager`，其创建、配置和销毁由宿主负责。
默认 Spring 自动装配已复用该 Bean；OAuth2 不创建或关闭用户令牌管理器。

原 `RedisAccessTokenManager(ReactiveRedisConnectionFactory)` 构造器已移除，依赖它的调用方须迁移到双参数构造器。
手动装配时，显式创建 Redis operations 和 `UserTokenManager`，并在宿主停止时关闭自己创建的
`RedisUserTokenManager`；容器装配时由容器销毁共享 Bean。
