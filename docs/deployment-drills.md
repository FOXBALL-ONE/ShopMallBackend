# 部署方隔离环境演练

在一次性 Debian 虚拟机使用脱敏测试数据、专用 PostgreSQL/Redis、沙箱凭据和测试邮箱。禁止从演练机访问生产数据库、渠道和部署主机。记录提交号、镜像 ID、开始与结束时间、预期指标和实际结果。

## 发布失败与恢复

在源代码根目录运行 `python3 docker/tests/release_test.py`。需要 Bash、GNU coreutils/tar、Node 24、Python 3 和 PyYAML。测试在临时目录模拟 Compose 和 HTTP，覆盖坏测试阻断、错误页面、旧镜像、停止或缺席服务及回滚失败。使用未安装生产 deploy.env 的机器。

在隔离机按 README 安装 Compose 文件和部署脚本。准备两个目录，每个目录装入同次构建的三个镜像 tar 和写有该次完整提交号的 `REVISION`。A 是已验证版本，B 的测试镜像可启动但无法通过应用探活。先建立 A 基线，再运行 B 并对照恢复结果。

```bash
set -euo pipefail
for version in A B; do
  (cd "$version"
   files=(backend-image.tar frontend-image.tar adnubFrontend-image.tar)
   sha256sum --binary "${files[@]}" > SHA256SUMS
   tar -czf "../$version.tgz" REVISION SHA256SUMS "${files[@]}")
done
sudo /usr/local/sbin/deploy-shopmall-release < A.tgz
compose=(sudo docker compose -p shopmall -f /opt/shopmall/compose.backend.yml -f /opt/shopmall/compose.frontends.yml)
"${compose[@]}" stop frontend
"${compose[@]}" rm --stop --force admin-frontend
rc=0
sudo /usr/local/sbin/deploy-shopmall-release < B.tgz > B.log 2>&1 || rc=$?
test "$rc" -ne 0
grep -F 'Restored the previous Compose state.' B.log
sudo cat /var/lib/shopmall-backend-update/previous-state.tsv
for s in backend frontend admin-frontend; do
  id=$("${compose[@]}" ps --all --quiet "$s")
  if [[ -n $id ]]; then sudo docker inspect -f '{{.Image}} {{.State.Status}}' "$id"; else echo "$s absent"; fi
done
```

验收 backend 原镜像且运行、frontend 原镜像且停止、admin-frontend 缺席。若恢复报错，先保留快照与 B.log，修复日志指示的故障后运行 `sudo /usr/local/sbin/deploy-shopmall-release < A.tgz`，按 README 验收三个应用。

## 数据恢复

在隔离机停止应用写入，使用模拟订单、上传文件和一条有足够长 TTL 的 Redis 标记。用同一时点的快照恢复到空库、空目录和新 Redis 实例。以下示例在本机 PostgreSQL 和专用 Redis 上运行，`SOURCE_DB` 是演练源库名，`TEST_STORAGE` 是演练上传目录。数据库账号须可新建演练数据库。

```bash
set -euo pipefail
umask 077
work=$(mktemp -d)
cd "$work"
target="shopmall_drill_$(date +%s)"
query='select order_no,status from orders order by order_no'
psql -XAt -v ON_ERROR_STOP=1 -d "${SOURCE_DB:?}" -c "$query" > orders.before
test -s orders.before
pg_dump -Fc -d "$SOURCE_DB" -f db.dump
tar -czf storage.tgz -C "${TEST_STORAGE:?}" .
(cd "$TEST_STORAGE" && find . -type f -exec sha256sum {} + | sort) > files.sha
test -s files.sha
redis-cli -h 127.0.0.1 -p 6379 SET drill:restore known EX 3600
redis-cli -h 127.0.0.1 -p 6379 --rdb dump.rdb
sha256sum db.dump storage.tgz dump.rdb > SHA256SUMS
sha256sum -c SHA256SUMS
createdb "$target"
pg_restore --exit-on-error --no-owner -d "$target" db.dump
psql -XAt -v ON_ERROR_STOP=1 -d "$target" -c "$query" > orders.after
cmp orders.before orders.after
mkdir storage redis
tar -xzf storage.tgz -C storage
(cd storage && sha256sum -c ../files.sha)
cp dump.rdb redis/
redis-server --dir "$PWD/redis" --port 16379 --bind 127.0.0.1 --daemonize yes --pidfile "$PWD/redis/pid"
test "$(redis-cli -p 16379 INFO server | tr -d '\r' | sed -n 's/^process_id://p')" = "$(cat redis/pid)"
test "$(redis-cli -p 16379 GET drill:restore)" = known
test "$(redis-cli -p 16379 TTL drill:restore)" -gt 0
```

将隔离应用的数据库、Redis、文件挂载指向恢复副本，用同版镜像与备份的测试签名密钥启动。登录测试账户，打开原订单和一个受保护附件，核对内容与摘要。记录最新已恢复订单时间与停写时间之差（数据缺口），以及从开始恢复到业务核验通过的耗时，分别与部署方 RPO、RTO 比较。

## 沙箱渠道

| 渠道 | 操作 | 核验 |
| --- | --- | --- |
| Stripe 测试模式 | 用客户测试账户创建订单，在测试 Checkout 完成支付；在测试 Dashboard 重发该订单的同一事件，再发起一次测试退款 | 对照事件 ID、订单号、币种金额，确认收款与退款各一次、库存和销量各变更一次，保存脱敏前后快照 |
| 支付宝沙箱 | 使用沙箱网关、测试商户和沙箱买家；完成支付，在渠道控制台重发该交易的已签名通知，核对查单结果 | 页面、后台和沙箱交易号及金额一致，重发后无重复入账。启用异步通知时核对响应正文为 success |
| 物流 | 用已启用承运商的测试账号或模拟网关创建运单，发送测试渠道提供的同一份签名轨迹两次，再投递签收 | 顾客和管理员看到相同运单、最新签收状态，同一轨迹只出现一次 |
| 邮件 | SMTP 指向隔离收件箱，用测试邮箱申请重置密码并完成一笔触发邮件的测试订单 | 收件人、链接域名和订单号属于演练环境，重置链接或验证码使用后重试被拒 |

未提供沙箱凭据的渠道记录为待验。记录渠道回执、业务结果和 UTC 时间，凭据与个人信息留在演练机。

## 容量

先约定目标并发、p95 延时、错误率和可用磁盘下限，演练数据量和限流设置应与目标相符。在专用后端主机本地执行以下只读商品查询，从低并发逐级加压。阈值由部署方按业务目标填写。每档记录容器内存、CPU、数据库连接和磁盘余量；超过阈值即停止升档。

```bash
set -euo pipefail
: "${P95_SECONDS:?填写允许的 p95 秒数}" "${MAX_ERROR_RATE:?填写允许的错误比例 0 到 1}"
for parallel in 1 4 8; do
  result=$(mktemp)
  seq 120 | xargs -P "$parallel" -I@ sh -c 'curl -s --max-time 5 -o /dev/null -w "%{http_code} %{time_total}\n" "http://127.0.0.1:8080/api/products?page=1&size=24" || true' > "$result"
  docker stats --no-stream
  df -h /opt/shopmall
  psql -X -d "${SOURCE_DB:?}" -c 'select state,count(*) from pg_stat_activity group by state'
  sort -nk2 "$result" | awk -v p="$P95_SECONDS" -v e="$MAX_ERROR_RATE" '
    $1 != "200" {bad++} {t[NR]=$2}
    END {if (NR!=120) exit 1; p95=t[114]; print "p95",p95,"errors",bad+0,"requests",NR;
         exit (p95>p || bad/NR>e)}'
done
```

单独统计 429、5xx 和超时。记录档位、请求数、数据规模、瓶颈和降载后恢复时间；读接口结果只用于商品查询容量预算。
