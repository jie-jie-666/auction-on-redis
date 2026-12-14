-- 【文章 29-9】【文章 27-12】外置脚本资源：把脚本独立成 .lua 文件，用 ClassPathResource 加载、setLocation 喂给 DefaultRedisScript。
-- 为什么外置：脚本与 Java 解耦，便于单独审阅、版本管理与跨服务复用；长脚本塞在 Java 字符串里既难读又难改。
-- 本脚本只做一件事：回显第一个参数，用来验证"资源加载成功 + 参数序列化形态"。
return ARGV[1]  -- 返回调用方传入的 ARGV[1]；经 StringRedisTemplate 时它是原始字符串字节故原样回显（若经 JSON 模板则会被加上双引号）