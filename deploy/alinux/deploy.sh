#!/usr/bin/env bash
# ============================================================================
# deploy.sh —— emotion-server + emotion-web 一键部署到阿里云
#             （Alibaba Cloud Linux，原生 MySQL 8.0，密码 SSH）
#
# 适用环境
#   · 服务器：Alibaba Cloud Linux 3（yum/dnf/conf.d，非 Ubuntu/Debian）
#   · 数据库：原生安装的 MySQL 8.0（非 Docker mysql:5.7）
#   · 登录：  root 密码 SSH（非密钥免密）——用本目录 scripts/ 下的 expect 驱动
#
# 与 scripts/deploy/（Ubuntu 方案）并存，按服务器系统二选一。
#
# 本机前置
#   1) 装了 expect（macOS/Linux 一般自带；没有则 brew install expect）
#   2) 装好 mvn 和一个可用 node（本机 node 若被 TRAE 自带坏二进制顶到 PATH 最前，
#      脚本会自动兜底探测 $HOME/.local/node 等真实 node）
#
# 环境变量
#   ALINUX_HOST        服务器公网 IP           【必填】；也可写在本机 deploy/alinux/deploy.env
#   ALINUX_SSH_USER    登录用户名              默认 root
#   ALINUX_SSH_PASS    登录密码                【必填】
#   ALINUX_MYSQL_PASS  服务器 MySQL root 密码   可选；为空则尝试从服务器 /root/mysql_pass.txt 读
#   EMOTION_DB_HOST    服务器上后端连 MySQL 用哪个主机   默认 localhost（库就在同一台机器上）
#   EMOTION_DB_PORT    上面那个端口                       默认 3306
#                      这两个只决定④步生成给**生产**用的那份配置里的 url；本机联调不受影响
#                      （本机读的是环境变量 ${MYSQL_IP:localhost} 或你自己那份未入库的 application-local.yml）。
#   SKIP_DB_INIT       默认 1。显式设为 0 时只创建空数据库，表结构由 Flyway 管理。
#   RELEASE_ARTIFACT_DIR  CI 已验证产物目录；空值时本地执行测试与构建。
#   ROTATE_JWT_SECRET  可选；=1 强制换一把新的 JWT 签名密钥，**会让所有在线会话立刻失效**
#                      （需要重新登录）。默认不换——密钥存在服务器 $REMOTE_APP/jwt.secret 里
#                      长期复用，所以发版不再等于踢人。只有怀疑密钥泄漏、或就是要清场时才用它。
#
# 用法
#   ALINUX_SSH_PASS='你的密码' bash deploy/alinux/deploy.sh
#   （主机地址从本机 deploy/alinux/deploy.env 读；不给这份文件就得在命令行一起导出 ALINUX_HOST）
#
# 流程（幂等，可重复执行）
#   ① 本机构建后端 fat jar + 前端 dist
#   ② 上传一台命令行手动 mkdir + 上传 jar / dist / 配置文件
#   ③ 按需创建空数据库，由 Flyway 执行迁移
#   ④ 写生产 application-local.yml、装 systemd 服务并启动后端(8080)
#   ⑤ 部署前端静态文件 + 配置 Nginx(80)，/api 反代 8080
#   ⑥ 健康检查（首页 200 + 登录接口探活）
# ============================================================================
set -euo pipefail

# ---------------- 配置区（环境变量覆盖） ----------------
BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPTS_DIR="$BASE_DIR/scripts"
CONFIG_DIR="$BASE_DIR/config"

# 服务器地址不进仓库：先看环境变量 ALINUX_HOST，再看本机那一份 deploy/alinux/deploy.env
#（被 .gitignore 挡住，只在跑部署的这台机器上）。两者都没有就停住——
# 留一个"默认 IP"等于任何一份拷贝都能往那台机器上推代码。
if [ -f "$BASE_DIR/deploy.env" ]; then
  set -a; . "$BASE_DIR/deploy.env"; set +a
fi
SERVER_IP="${ALINUX_HOST:?服务器地址没配：导出 ALINUX_HOST，或在本机 deploy/alinux/deploy.env 里写一行 ALINUX_HOST=...（见 deploy.env.example）}"
SSH_USER="${ALINUX_SSH_USER:-root}"
SSH_PASS="${ALINUX_SSH_PASS:?必须设置 ALINUX_SSH_PASS（服务器 SSH 登录密码）}"
MYSQL_PASS="${ALINUX_MYSQL_PASS:-}"
# ④ 步生成给生产用的那份配置里，后端连 MySQL 用哪个地址。默认库就在同一台机器上。
# 校验形状：这两个值要经 sed 进 yml，让它带 `/`、`&` 或换行就能改写整份配置。
DB_HOST="${EMOTION_DB_HOST:-localhost}"
DB_PORT="${EMOTION_DB_PORT:-3306}"
# die() 还没定义（在下面的函数区），这里直接自己退出。
printf '%s' "$DB_HOST" | grep -qE '^[A-Za-z0-9._-]+$' || {
  echo "[ERROR] EMOTION_DB_HOST 形状不对：'$DB_HOST'（只允许字母数字和 . _ -）" >&2; exit 1; }
printf '%s' "$DB_PORT" | grep -qE '^[0-9]+$' || {
  echo "[ERROR] EMOTION_DB_PORT 不是数字：'$DB_PORT'" >&2; exit 1; }

REMOTE_APP=/opt/emotion/app      # 后端 jar + application-local.yml 目录
REMOTE_WEB=/var/www/emotion-web  # 前端静态页根目录

PROJECT_ROOT="$(cd "$BASE_DIR/../.." && pwd)"    # emotion 项目根
RELEASE_SHA="$(git -C "$PROJECT_ROOT" rev-parse HEAD)"
PUBLIC_BASE="${EMOTION_PUBLIC_BASE:-/emotion/}"
case "$PUBLIC_BASE" in /|/emotion/) ;; *) echo "无效的站点路径" >&2; exit 1 ;; esac

TMP_DIR="$(mktemp -d)"                            # 本次部署临时工作目录
LOG_SSH="$TMP_DIR/remote.log"                     # 远端命令输出留痕

# ---------------- 工具函数 ----------------
log()  { echo "==> $*"; }
warn() { echo "[WARN] $*"; }
die()  { echo "[ERROR] $*" >&2; exit 1; }

# 远端执行命令：stdout 写留痕文件（verbose）
remote_exec() {
  expect "$SCRIPTS_DIR/ssh_run.exp" "$SERVER_IP" "$SSH_USER" "$SSH_PASS" "$1" "$LOG_SSH"
}

# 远端执行命令并**返回其 stdout**（capture），供变量取值用
remote_capture() {
  expect "$SCRIPTS_DIR/ssh_run.exp" "$SERVER_IP" "$SSH_USER" "$SSH_PASS" "$1" "" 2>/dev/null
}

# 上传本地→远端（scp 不建目录，调用前请确保远端目录已 mkdir）
upload() {
  expect "$SCRIPTS_DIR/scp_push.exp" "$SERVER_IP" "$SSH_USER" "$SSH_PASS" "$1" "$2"
}

# 找一个真正能运行的真实 node（本机 PATH 最前的可能是 TRAE 自带坏二进制）
find_real_node() {
  # 1) 优先用 PATH 里能真正运行的 node：CI(GitHub Actions setup-node / 本机常规安装)都靠它。
  local n
  if n="$(command -v node 2>/dev/null)" && [ -n "$n" ]; then
    if "$n" -v >/dev/null 2>&1; then
      echo "$n"
      return 0
    fi
  fi
  # 2) 兜底：本机 node 若被 TRAE 自带坏二进制顶到 PATH 最前（-v 会失败），
  #    就走下面的白名单找到真实 node；CI 走到这说明 PATH 里没有可用 node，多半会 die。
  for cand in "$HOME/.local/node/bin/node" /usr/local/bin/node /opt/homebrew/bin/node; do
    if [ -x "$cand" ] && "$cand" -v >/dev/null 2>&1; then
      echo "$cand"
      return 0
    fi
  done
  return 1
}

# ---------------- ① 本机构建 ----------------
build() {
  if [[ -n "${RELEASE_ARTIFACT_DIR:-}" ]]; then
    local artifacts=("$RELEASE_ARTIFACT_DIR"/emotion-server/target/emotion-server-*.jar)
    [[ -f "${artifacts[0]}" && -f "$RELEASE_ARTIFACT_DIR/emotion-web/dist/index.html" ]] || die "缺少已验证产物"
    [[ "$(cat "$RELEASE_ARTIFACT_DIR/emotion-web/dist/release.txt")" == "$RELEASE_SHA" ]] || die "构建与发布提交不一致"
    grep -Fq "src=\"${PUBLIC_BASE}assets/" "$RELEASE_ARTIFACT_DIR/emotion-web/dist/index.html" || die "前端产物路径与发布路径不一致"
    cp "${artifacts[0]}" "$TMP_DIR/emotion-server.jar"
    cp -r "$RELEASE_ARTIFACT_DIR/emotion-web/dist" "$TMP_DIR/web"
    return
  fi
  log "① [1/6] 构建后端 fat jar"
  ( cd "$PROJECT_ROOT/emotion-server" && mvn -q clean verify )
  local jar
  jar="$(ls "$PROJECT_ROOT"/emotion-server/target/emotion-server-*.jar 2>/dev/null | grep -v '\.original$' | head -n1)"
  [ -n "$jar" ] || die "找不到 emotion-server fat jar，请检查 mvn 是否成功"
  cp "$jar" "$TMP_DIR/emotion-server.jar"

  log "① [1/6] 构建前端 dist"
  local node
  node="$(find_real_node)" || die "本机找不到可用 node"
  log "      使用 node: $node (v$("$node" -v | sed s/^v//))"
  ( cd "$PROJECT_ROOT/emotion-web" && "$node" node_modules/vite/bin/vite.js build --base "$PUBLIC_BASE" )
  cp -r "$PROJECT_ROOT/emotion-web/dist" "$TMP_DIR/web"
  printf '%s\n' "$RELEASE_SHA" > "$TMP_DIR/web/release.txt"
}

# ---------------- ③ 服务器 MySQL 建库 + 导入 ----------------
# 单独拆出来：④ 生成 application-local.yml 也要用这个密码，跳过导入时同样得先拿到
resolve_mysql_pass() {
  # 初次环境已经按约定把 MySQL root 密码存到 /root/mysql_pass.txt（MYSQL_ROOT_PASS=xxx）
  if [ -z "$MYSQL_PASS" ]; then
    local got
    got="$(remote_capture "grep -o 'MYSQL_ROOT_PASS=.*' /root/mysql_pass.txt 2>/dev/null | head -n1")"
    # expect 的 stdout 带 \r 等噪声，不能用 ${got#PASS=} 剥前缀（会连噪声一起当密码）
    MYSQL_PASS="$(printf '%s\n' "$got" | tr -d '\r' \
                  | grep -o 'MYSQL_ROOT_PASS=.*' | head -n1 \
                  | cut -d= -f2- | sed 's/[[:space:]]*$//')"
  fi
  [ -n "$MYSQL_PASS" ] || die "无法取得服务器 MySQL root 密码，请用 ALINUX_MYSQL_PASS 传入"
}

# ---------------- JWT 签名密钥：一次生成、长期复用 ----------------
# 以前这里是每次发版 openssl rand 一把新的，于是「发版」在效果上等价于「全员踢下线」。
# 但登录状态本来就有服务端权威源——t_user.token_version（见 SingleSessionService），
# 换签名钥匙对安全性没有额外贡献，只是让旧 token 验不过签名而已。所以改成持久化复用。
# 密钥放 $REMOTE_APP/jwt.secret（600，只在服务器上，不进 git）。
JWT_SECRET=""
JWT_SECRET_FILE="$REMOTE_APP/jwt.secret"

resolve_jwt_secret() {
  if [ "${ROTATE_JWT_SECRET:-0}" = "1" ]; then
    JWT_SECRET="$(openssl rand -hex 32)"
    log "      JWT 密钥：ROTATE_JWT_SECRET=1，强制轮换（本次之后所有在线会话都要重新登录）"
    save_jwt_secret          # 不写回去的话，下次发版读到的还是旧那把，轮换会被悄悄撤销
    return 0
  fi
  local got adopted
  # 正常路径：读服务器上那一份。expect 落的是 pty 输出，带 \r 和提示符噪声，
  # 所以只认「整行正好 64 位小写 hex」这一个形状（-x 是全行匹配），凑不上就当没有——
  # 宁可新生成，也不能把一个被噪声截过的字符串当密钥用（那等于悄悄换了钥匙、把人踢了还没线索）。
  got="$(remote_capture "cat $JWT_SECRET_FILE 2>/dev/null" || true)"
  JWT_SECRET="$(printf '%s\n' "$got" | tr -d '\r' | grep -oxE '[0-9a-f]{64}' | head -n1 || true)"
  if [ -n "$JWT_SECRET" ]; then
    log "      JWT 密钥：复用 $JWT_SECRET_FILE（发版不再踢人）"
    return 0
  fi
  # 第一次换成这套机制时服务器上还没有那份文件，但现网 application-local.yml 里就躺着**正在用的**那把。
  # 先把它接管过来，这样第一次跑新脚本也不会把当时在线的人踢掉。
  # 必须按行锚定 `secret:` 取值：同一个文件里 datasource 的 password 行排在它**前面**，
  # 一旦哪天口令也是 64 位 hex，整文件 grep 会先命中口令——那等于悄悄把签名钥匙换成数据库口令，
  # 既踢了所有人，又把口令塞进签名路径。
  got="$(remote_capture "grep -E '^[[:space:]]*secret:[[:space:]]*[0-9a-f]{64}[[:space:]]*$' $REMOTE_APP/application-local.yml 2>/dev/null | head -n1" || true)"
  adopted="$(printf '%s\n' "$got" | tr -d '\r' \
              | sed -nE 's/^[[:space:]]*secret:[[:space:]]*([0-9a-f]{64})[[:space:]]*$/\1/p' \
              | grep -oxE '[0-9a-f]{64}' | head -n1 || true)"
  if [ -n "$adopted" ]; then
    JWT_SECRET="$adopted"
    log "      JWT 密钥：服务器上还没有 $JWT_SECRET_FILE，从现网配置接管（在线会话不受影响）"
  else
    JWT_SECRET="$(openssl rand -hex 32)"
    log "      JWT 密钥：没取到可复用的密钥，新生成一把（首次环境，或上次没落盘）"
  fi
  save_jwt_secret
}

# 把当前 JWT_SECRET 写回服务器，下次发版就靠它续命。
save_jwt_secret() {
  # 用 remote_capture 而不是 remote_exec：后者会把远端输出写进 $LOG_SSH 留痕文件，
  # 密钥不该跟着落一份本地日志。值本身只含 hex，单引号包起来没有注入面。
  remote_capture "umask 077 && printf '%s' '$JWT_SECRET' > $JWT_SECRET_FILE && chmod 600 $JWT_SECRET_FILE && echo JWT_SECRET_SAVED" 2>/dev/null \
    | grep -q JWT_SECRET_SAVED \
    || warn "      JWT 密钥没能写入 $JWT_SECRET_FILE：下次发版会重新生成，届时会踢人"
}

# 用模板 + 真实值生成生产 application-local.yml（只写 $TMP_DIR，上传由调用方做）。
render_local_yml() {
  # 替换只认那两个「值行」，不做全文 g 替换。模板头部的说明注释里就写着占位符的名字，
  # 全文替换会顺手把真值也糊进注释——上一版就是这么把 JWT 密钥复制成了两份
  # （现网 application-local.yml 里就躺着一把真密钥，而那个文件当时是 644）。
  # 分隔符仍用 /：所以 MYSQL_PASS 不能含 / 与 &（README 已写死这条约束）。
  # 渲染在 mac 上跑（BSD sed）：BSD sed 遇到第一个脚本之后就不再接参数，
  # 所以两条表达式必须挂在同一个 -E 下面写成 -e ... -e ...，否则第二条会被当成文件名。
  # url 那条按整行锚定（`url: jdbc:mysql://占位:占位/...`），所以模板头部注释里写的
  # __MYSQL_HOST__ 只是名字，不会被换成真值——和口令/密钥同一套纪律。
  sed -E -e "s|^([[:space:]]*url:[[:space:]]*)jdbc:mysql://__MYSQL_HOST__:__MYSQL_PORT__|\1jdbc:mysql://$DB_HOST:$DB_PORT|" \
         -e "s/^([[:space:]]*password:[[:space:]]*)__MYSQL_PASSWORD__[[:space:]]*\$/\1$MYSQL_PASS/" \
         -e "s/^([[:space:]]*secret:[[:space:]]*)__JWT_SECRET__[[:space:]]*\$/\1$JWT_SECRET/" \
      "$CONFIG_DIR/application-local.yml.template" > "$TMP_DIR/application-local.yml"

  # 占位符没被换掉＝④ 步会把一份字面量 __MYSQL_HOST__ 的配置推上线，
  # 后端连库直接崩。锚定式最容易坏（模板那行改了写法就悄悄不匹配），所以在这里数一遍。
  if grep -qE '^[[:space:]]*url:.*__MYSQL_(HOST|PORT)__' "$TMP_DIR/application-local.yml"; then
    die "生成的 application-local.yml 里 url 行的库地址占位符没被替换，已中止，不上传这份配置"
  fi
  grep -q "jdbc:mysql://$DB_HOST:$DB_PORT/" "$TMP_DIR/application-local.yml" \
    || die "生成的 application-local.yml 里没有 jdbc:mysql://$DB_HOST:$DB_PORT/，④ 步中止"

  # 真值在这份文件里各只允许出现一次。多出来的那一份一定在注释里，
  # 而它马上就会被上传成一个全世界可读的文件——宁可发版在这里停住。
  local pw_n jwt_n
  pw_n="$(grep -Fc -- "$MYSQL_PASS" "$TMP_DIR/application-local.yml" || true)"
  jwt_n="$(grep -Fc -- "$JWT_SECRET" "$TMP_DIR/application-local.yml" || true)"
  if [ "$pw_n" != "1" ] || [ "$jwt_n" != "1" ]; then
    die "生成的 application-local.yml 里 MySQL 口令出现 $pw_n 次、JWT 密钥 $jwt_n 次（都应正好 1 次），已中止，不上传这份配置"
  fi
}

server_mysql_init() {
  log "③ [3/6] 创建数据库（如需），Flyway 负责迁移"
  resolve_mysql_pass
  remote_exec "mysql -uroot -p\"$MYSQL_PASS\" -e 'CREATE DATABASE IF NOT EXISTS emotion_dashboard CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci'"
}

# ---------------- ④ 后端：传 jar + 生成生产配置 + 起 systemd ----------------
server_deploy_backend() {
  log "④ [4/6] 部署后端 jar + 生产配置 + systemd 服务"

  # 先传 .new 再换名：就地覆盖会把运行中进程仍在加载的那个 jar 截断重写，
  # mv 是换指针，旧进程继续用原 inode，重启后才切到新包
  upload "$TMP_DIR/emotion-server.jar" "$REMOTE_APP/emotion-server.jar.new"

  # 用模板 + 真实值生成生产 application-local.yml。
  # MySQL 密码每次现取；JWT 密钥复用服务器上的 $JWT_SECRET_FILE（见 resolve_jwt_secret），
  # 所以发版不再让在线会话失效——想主动清场才 ROTATE_JWT_SECRET=1。
  resolve_jwt_secret
  render_local_yml
  upload "$TMP_DIR/application-local.yml" "$REMOTE_APP/application-local.yml.new"

  upload "$CONFIG_DIR/emotion-server.service" "/tmp/emotion-server.service"
  # chmod 600：application-local.yml 是 scp 落下来的，默认 644＝本机任何账号都能读走 DB 口令和签名密钥。
  # 服务跑在 root 下（unit 没有 User=），收紧到 600 不影响它读自己的配置。
  remote_exec "chmod 600 $REMOTE_APP/application-local.yml.new &&
               if [ -f $REMOTE_APP/emotion-server.jar ]; then cp -p $REMOTE_APP/emotion-server.jar $REMOTE_APP/emotion-server.jar.previous.$RELEASE_SHA; fi &&
               if [ -f $REMOTE_APP/application-local.yml ]; then cp -p $REMOTE_APP/application-local.yml $REMOTE_APP/application-local.yml.previous.$RELEASE_SHA; fi &&
               if [ -f /etc/systemd/system/emotion-server.service ]; then cp -p /etc/systemd/system/emotion-server.service $REMOTE_APP/emotion-server.service.previous.$RELEASE_SHA; fi &&
               mv -f $REMOTE_APP/application-local.yml.new $REMOTE_APP/application-local.yml &&
               mv -f $REMOTE_APP/emotion-server.jar.new $REMOTE_APP/emotion-server.jar &&
               cp /tmp/emotion-server.service /etc/systemd/system/emotion-server.service &&
               systemctl daemon-reload &&
               systemctl enable emotion-server &&
               systemctl restart emotion-server &&
               echo BACKEND_STARTED"
}

# ---------------- ⑤ 前端：传 dist + 配 Nginx ----------------
server_deploy_frontend() {
  log "⑤ [5/6] 部署前端静态文件 + Nginx"

  ( cd "$TMP_DIR" && tar -czf dist.tgz -C web . )
  upload "$TMP_DIR/dist.tgz" "/tmp/dist.tgz"
  remote_exec "set -e
               stage=\$(mktemp -d $REMOTE_WEB/.stage.XXXXXX)
               trap 'rm -rf -- \"\$stage\"' EXIT
               tar -xzf /tmp/dist.tgz -C \"\$stage\"
               find \"\$stage\" -type d -exec chmod 755 {} +
               find \"\$stage\" -type f -exec chmod 644 {} +
               test \"\$(cat \"\$stage/release.txt\")\" = '$RELEASE_SHA'
               if [ -f $REMOTE_WEB/index.html ]; then cp -p $REMOTE_WEB/index.html $REMOTE_WEB/.index.previous.$RELEASE_SHA; fi
               if [ -f $REMOTE_WEB/release.txt ]; then cp -p $REMOTE_WEB/release.txt $REMOTE_WEB/.release.previous.$RELEASE_SHA; fi
               mkdir -p $REMOTE_WEB/assets
               cp -a \"\$stage/assets/.\" $REMOTE_WEB/assets/
               mv \"\$stage/index.html\" $REMOTE_WEB/index.html
               mv \"\$stage/release.txt\" $REMOTE_WEB/release.txt"

  if [[ "$PUBLIC_BASE" == /emotion/ ]]; then
    remote_exec "test -f /etc/nginx/conf.d/emotion.locations && test \"\$(readlink -f /var/www/emotion)\" = \"\$(readlink -f $REMOTE_WEB)\" && nginx -t"
    return
  fi

  upload "$CONFIG_DIR/emotion-web.conf" "/tmp/emotion-web.conf"
  remote_exec "if [ -f /etc/nginx/conf.d/emotion-web.conf ]; then cp -p /etc/nginx/conf.d/emotion-web.conf $REMOTE_APP/nginx.previous.$RELEASE_SHA; fi &&
               cp /tmp/emotion-web.conf /etc/nginx/conf.d/emotion-web.conf &&
               nginx -t &&
               nginx -s reload &&
               echo NGINX_RELOADED"
}

# ---------------- ⑥ 健康检查 ----------------
backend_health() {
  remote_exec "for i in \$(seq 1 45); do
     if systemctl is-active --quiet emotion-server && curl -fsS -m 2 http://127.0.0.1:8080/actuator/health | grep -q '\"status\":\"UP\"'; then exit 0; fi
     sleep 2
   done
   journalctl -u emotion-server -n 45 --no-pager
   exit 1"
}

health_check() {
  log "⑥ [6/6] 验证首页、版本和 API"
  curl -fsS -m 8 "http://$SERVER_IP$PUBLIC_BASE" >/dev/null || return 1
  [[ "$(curl -fsS -m 8 "http://$SERVER_IP${PUBLIC_BASE}release.txt?version=$RELEASE_SHA")" == "$RELEASE_SHA" ]] || return 1
  [[ "$(curl -s -o /dev/null -m 8 -w '%{http_code}' "http://$SERVER_IP/api/auth/ping")" == 401 ]]
}

restore_previous() {
  warn "发布验证失败，尝试切回之前的应用产物"
  remote_exec "if [ -f $REMOTE_APP/emotion-server.jar.previous.$RELEASE_SHA ]; then
      mv -f $REMOTE_APP/emotion-server.jar.previous.$RELEASE_SHA $REMOTE_APP/emotion-server.jar
      if [ -f $REMOTE_APP/application-local.yml.previous.$RELEASE_SHA ]; then mv -f $REMOTE_APP/application-local.yml.previous.$RELEASE_SHA $REMOTE_APP/application-local.yml; fi
      if [ -f $REMOTE_APP/emotion-server.service.previous.$RELEASE_SHA ]; then cp -p $REMOTE_APP/emotion-server.service.previous.$RELEASE_SHA /etc/systemd/system/emotion-server.service; fi
      systemctl daemon-reload
      systemctl restart emotion-server
    fi
    if [ -f $REMOTE_WEB/.index.previous.$RELEASE_SHA ]; then mv -f $REMOTE_WEB/.index.previous.$RELEASE_SHA $REMOTE_WEB/index.html; fi
    if [ -f $REMOTE_WEB/.release.previous.$RELEASE_SHA ]; then mv -f $REMOTE_WEB/.release.previous.$RELEASE_SHA $REMOTE_WEB/release.txt; fi
    if [ -f $REMOTE_APP/nginx.previous.$RELEASE_SHA ]; then
      cp -p $REMOTE_APP/nginx.previous.$RELEASE_SHA /etc/nginx/conf.d/emotion-web.conf
      nginx -t && nginx -s reload
    fi" || true
}

# ---------------- 主流程 ----------------
main() {
  log "开始部署 emotion → http://$SERVER_IP/ ($SSH_USER)"
  command -v expect >/dev/null || die "本机缺 expect，请安装（macOS: brew install expect）"

  build                 # ① 构建（jar + dist 都进 $TMP_DIR）

  log "② [2/6] 准备远端目录"
  remote_exec "mkdir -p $REMOTE_APP $REMOTE_WEB"

  if [ "${SKIP_DB_INIT:-1}" = "1" ]; then
    log "③ [3/6] 沿用服务器现有数据库"
    resolve_mysql_pass
  else
    server_mysql_init
  fi
  set -E
  trap 'restore_previous; exit 1' ERR
  server_deploy_backend
  backend_health
  server_deploy_frontend
  health_check
  trap - ERR

  log "部署完成 ✔  浏览器打开 http://$SERVER_IP$PUBLIC_BASE"
  log "远端后端日志: journalctl -u emotion-server -f（生产配置见 $REMOTE_APP/application-local.yml）"
}

main