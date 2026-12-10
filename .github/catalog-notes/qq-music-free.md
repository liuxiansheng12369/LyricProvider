QQ音乐简洁版歌词支持 1.0.3

- 适配简洁版 1.1.5：曲目回调方法签名由 (long, String, String) 改为 (String, String, long)，旧的固定位次匹配失效导致完全取不到词，现按“3 个参数含 2 个 String 与 1 个 Long”识别，新旧两种布局都兼容
- 通知令牌补丁加版本闸：1.1.5 起不在自带 framework 媒体会话的版本上补 android.mediaSession，避免两套令牌抢同一张通知的会话绑定；1.1.0 及更早行为不变
- 令牌只在 STATE_PLAYING 会话上更新，闲置会话不再抢占，缓解歌词忽隐忽现与音乐岛抖动