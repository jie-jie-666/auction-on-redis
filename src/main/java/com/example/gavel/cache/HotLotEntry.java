package com.example.gavel.cache;

import com.example.gavel.entity.Lot;

/**
 * 【文章 27-16】热点拍品逻辑过期包装：HOT_LOT 键的值形态 = 业务数据 + 逻辑过期时刻。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：热点拍品（如镇场重器）瞬时读并发极高，
 *       若键设物理 TTL，到期瞬间键消失，成千上万请求同时回源数据库——缓存击穿。
 *       逻辑过期方案让键<b>永不物理过期</b>，过期时间写在值内部：
 *       到期后所有读请求仍能从 Redis 拿到旧数据立即返回（不阻塞、不回源），
 *       仅由抢到互斥锁的一个线程异步重建。Redis 在这里承担
 *       "永远有值可读"的兜底存储，这是本地缓存做不到的（进程重启即空）。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存速度——过期判定前的每次读都是
 *       微秒级 GET；② 键可长期驻留（不设 TTL）——击穿窗口被彻底消除；
 *       ③ 分布式共享——多实例看到同一份旧数据与同一个 logicalExpireAt，
 *       重建互斥锁（Redisson）才能跨实例生效。</li>
 *   <li><b>怎么实现</b>：本包装类两个字段——data 承载 Lot（可为 null 表示
 *       "拍品不存在"的哨兵语义），logicalExpireAt 存 epoch 毫秒。
 *       读时比较 System.currentTimeMillis() 与 logicalExpireAt：
 *       未过期直接返回；已过期 tryLock 成功者提交异步重建，全员返回旧值。</li>
 *   <li><b>同等或更优替代</b>：互斥重建（SETNX/Redisson 锁 + 同步回源）能保证
 *       一致性更强（读到的一定是新数据），但代价是未拿锁线程阻塞等待——
 *       热点场景可用性优先，逻辑过期更优；Caffeine 本地缓存 + refreshAfterWrite
 *       也能异步刷新，但只有单机视野，多实例各自回源，DB 压力乘以实例数，
 *       不如 Redis 共享一份。逻辑过期的边界：重建完成前读到的是旧数据，
 *       对"价格必须实时精确"的出价校验路径不适用（那条路径走 DB+分布式锁）。</li>
 * </ul>
 *
 * <p>语法机制：非 final POJO + 无参构造 + getter/setter——与实体同一形态纪律，
 * NON_FINAL 类型指纹才会写入 @class，读回还原为本类而非 LinkedHashMap。
 * logicalExpireAt 用 long epoch 毫秒而非 LocalDateTime：过期判定是纯数值比较
 * （now &gt; logicalExpireAt），long 比较零时区歧义、零对象分配；
 * LocalDateTime 还要考虑时区与序列化形态，徒增复杂度。
 */
public class HotLotEntry {

    /** 业务载荷：真实 Lot；null 表示"拍品不存在"的哨兵语义（防穿透与逻辑过期合流） */
    private Lot data;

    /** 逻辑过期时刻（epoch 毫秒）：键本身不设物理 TTL，过期判定完全由本字段驱动 */
    private long logicalExpireAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口，先建空对象再逐字段 set */
    public HotLotEntry() {
    }

    /**
     * 【文章 27-16】全参构造：重建缓存时一次装配"数据+新过期时刻"。
     * 两个参数缺一不可——只给数据不给过期时刻，读侧无法判断陈旧度。
     */
    public HotLotEntry(Lot data, long logicalExpireAt) {
        this.data = data;
        this.logicalExpireAt = logicalExpireAt;
    }

    /** 【文章 27-16】载荷访问器：读侧取 Lot 渲染详情；null 时按"不存在"处理 */
    public Lot getData() {
        return data;
    }

    /** 【文章 27-16】载荷设置器：Jackson 反序列化与重建装配用 */
    public void setData(Lot data) {
        this.data = data;
    }

    /** 【文章 27-16】逻辑过期时刻访问器：与当前毫秒比较判定是否触发异步重建 */
    public long getLogicalExpireAt() {
        return logicalExpireAt;
    }

    /** 【文章 27-16】逻辑过期时刻设置器：重建时写入 now + HOT_LOGICAL_BASE */
    public void setLogicalExpireAt(long logicalExpireAt) {
        this.logicalExpireAt = logicalExpireAt;
    }
}