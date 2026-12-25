-- 语句里带着明文口令：这个会话里不管成败、快慢，都不写进服务器日志。
SET log_statement = 'none';
SET log_min_duration_statement = -1;
SET log_min_error_statement = 'panic';
\getenv role FLEET_ROLE
\getenv password FLEET_ROLE_PASSWORD
ALTER ROLE :"role" PASSWORD :'password';
