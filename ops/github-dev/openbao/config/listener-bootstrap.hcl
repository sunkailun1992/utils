# 首次启动用（第 2、3 步）：只在容器回环地址开明文，编排不映射宿主端口；初始化、生成中间 CA 请求、导入签好的中间 CA
# 都在容器里用 bao 做。第 4 步换成 listener-tls.hcl 并删掉本文件。
listener "tcp" {
  address     = "127.0.0.1:8200"
  tls_disable = true
}
