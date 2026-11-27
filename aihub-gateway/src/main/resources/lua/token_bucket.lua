-- Redis 令牌桶限流脚本（原子执行 refill + 扣减）
-- KEYS[1] = 桶 key；ARGV: capacity, refillPerSec, nowMillis, requested
-- 返回：{allowed(0/1), remainingTokens}

local key = KEYS[1]
local capacity = tonumber(ARGV[1])
local refillPerSec = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])

local b = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(b[1])
local ts = tonumber(b[2])

if tokens == nil then tokens = capacity end
if ts == nil then ts = now end

-- 按流逝时间补充令牌，不超过容量
local refill = math.max(0, now - ts) * refillPerSec / 1000.0
tokens = math.min(capacity, tokens + refill)

local allowed = 0
if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
end

redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
-- 过期时间：桶清空所需时长的 2 倍 + 60s 兜底，避免冷桶常驻内存
local ttlMs = math.ceil((capacity / refillPerSec) * 2000) + 60000
redis.call('PEXPIRE', key, ttlMs)

return {allowed, tostring(tokens)}
