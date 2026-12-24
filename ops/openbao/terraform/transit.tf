# 第三期（用户上下文令牌，计划取舍 3）：user 签事务令牌的钥只在 Transit 里，类型 ecdsa-p256、不可导出、不许删。
# 每周自动轮换一版（OpenBao 每小时检查一次是否到期）；user 按各版本的创建时间算出轮换阶段：新版本立即发布进公钥集合，
# 创建满 10 分钟才用它签名，被接替的版本再留“令牌寿命 300 秒加 60 秒”后移出公钥集合。
# 不提高 min_decryption_version、不 trim：前者会让旧公钥从读钥接口消失，后者删除后不可恢复（代价：版本数每周加一）。

resource "vault_mount" "transit" {
  path        = "transit"
  type        = "transit"
  description = "Transaction token signing keys (user signs, every service verifies with the published public keys)"
  # 签名钥只在这个挂载里：同 pki 挂载，不许 Terraform 删掉重建（重建等于换钥，在途令牌全部验不过）
  lifecycle {
    prevent_destroy = true
  }
}

resource "vault_transit_secret_backend_key" "txn_token" {
  backend            = vault_mount.transit.path
  name               = local.txn_signing_key
  type               = "ecdsa-p256"
  exportable         = false
  deletion_allowed   = false
  auto_rotate_period = 604800
}
