//! 直连模式端侧长期记忆：独立持久化在 `{files_dir}/direct_memory.json`（Unix 权限 0600）。
//!
//! 特点：
//! - 原子写（先写 `.tmp` 再 rename），避免断电损坏；
//! - 单条长度 ≤ 200 字，同内容自动去重刷新时间戳，总上限 60 条（超限淘汰最旧条目）；
//! - 每轮直连对话自动以简洁分条形式注入 system prompt，不写入普通 `config_json`。

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

const MEMORY_FILE_NAME: &str = "direct_memory.json";
const MAX_ITEMS: usize = 60;
const MAX_CONTENT_CHARS: usize = 200;

static MEM_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MemoryItem {
    pub id: String,
    pub content: String,
    #[serde(default = "default_category")]
    pub category: String,
    #[serde(default)]
    pub updated_at_ms: u64,
}

fn default_category() -> String {
    "other".to_string()
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn memory_path(files_dir: &Path) -> PathBuf {
    files_dir.join(MEMORY_FILE_NAME)
}

fn normalize_category(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "preference" | "偏好" => "preference".to_string(),
        "fact" | "事实" => "fact".to_string(),
        "family" | "家人" => "family".to_string(),
        "habit" | "习惯" => "habit".to_string(),
        _ => "other".to_string(),
    }
}

fn clean_content(raw: &str) -> String {
    let collapsed: String = raw
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    let trimmed = collapsed.trim();
    if trimmed.chars().count() <= MAX_CONTENT_CHARS {
        trimmed.to_string()
    } else {
        trimmed.chars().take(MAX_CONTENT_CHARS).collect()
    }
}

fn write_items(files_dir: &Path, items: &[MemoryItem]) -> Result<(), String> {
    fs::create_dir_all(files_dir).map_err(|e| format!("创建记忆目录失败：{}", e))?;
    let target = memory_path(files_dir);
    let tmp = files_dir.join(format!("{}.tmp.{}", MEMORY_FILE_NAME, MEM_SEQ.fetch_add(1, Ordering::Relaxed)));
    let bytes = serde_json::to_vec_pretty(items)
        .map_err(|e| format!("序列化记忆失败：{}", e))?;
    fs::write(&tmp, &bytes).map_err(|e| format!("写入临时记忆文件失败：{}", e))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    }
    if let Err(e) = fs::rename(&tmp, &target) {
        // Windows 上目标文件已存在时 rename 可能失败，回退直接覆盖写
        let _ = fs::remove_file(&tmp);
        fs::write(&target, &bytes).map_err(|e2| format!("保存记忆文件失败：{} / {}", e, e2))?;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&target, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

/// 列出全部记忆条目（按 `updated_at_ms` 倒序）。
pub fn list(files_dir: &Path) -> Vec<MemoryItem> {
    let p = memory_path(files_dir);
    let Ok(raw) = fs::read_to_string(&p) else {
        return Vec::new();
    };
    let mut items: Vec<MemoryItem> = serde_json::from_str(&raw).unwrap_or_default();
    items.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    items
}

/// 保存一条记忆：清洗截断（≤200 字）、同内容去重刷新时间戳、超过 60 条自动淘汰最旧条目。
pub fn save(files_dir: &Path, content: &str, category: &str) -> Result<MemoryItem, String> {
    let cleaned = clean_content(content);
    if cleaned.is_empty() {
        return Err("记忆内容不能为空".to_string());
    }
    let cat = normalize_category(category);
    let ts = now_ms();
    let mut items = list(files_dir);

    if let Some(existing) = items
        .iter_mut()
        .find(|it| it.content.eq_ignore_ascii_case(&cleaned))
    {
        existing.content = cleaned;
        if cat != "other" {
            existing.category = cat;
        }
        existing.updated_at_ms = ts;
        let saved = existing.clone();
        items.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
        write_items(files_dir, &items)?;
        return Ok(saved);
    }

    let seq = MEM_SEQ.fetch_add(1, Ordering::Relaxed);
    let item = MemoryItem {
        id: format!("mem_{}_{}", ts, seq),
        content: cleaned,
        category: cat,
        updated_at_ms: ts,
    };
    items.push(item.clone());
    items.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    if items.len() > MAX_ITEMS {
        items.truncate(MAX_ITEMS);
    }
    write_items(files_dir, &items)?;
    Ok(item)
}

/// 删除记忆：优先按精确 `id` 匹配，未命中则按关键词（大小写不敏感包含匹配）删除。
pub fn delete(files_dir: &Path, id_or_keyword: &str) -> Result<usize, String> {
    let key = id_or_keyword.trim();
    if key.is_empty() {
        return Err("请提供要删除的记忆 ID 或关键词".to_string());
    }
    let mut items = list(files_dir);
    let before = items.len();
    let has_exact_id = items.iter().any(|it| it.id == key);
    if has_exact_id {
        items.retain(|it| it.id != key);
    } else {
        let low = key.to_ascii_lowercase();
        items.retain(|it| !it.content.to_ascii_lowercase().contains(&low));
    }
    let removed = before.saturating_sub(items.len());
    if removed > 0 {
        write_items(files_dir, &items)?;
    }
    Ok(removed)
}

/// 清空全部记忆。
pub fn clear(files_dir: &Path) -> Result<(), String> {
    let p = memory_path(files_dir);
    if p.exists() {
        fs::remove_file(&p).map_err(|e| format!("清空记忆失败：{}", e))?;
    }
    Ok(())
}

/// 格式化为系统提示词片段；无记忆时返回空串。
pub fn format_for_system_prompt(files_dir: &Path) -> String {
    let items = list(files_dir);
    if items.is_empty() {
        return String::new();
    }
    let mut out = String::from("以下是你之前记住的关于用户的长期记忆，请在合适时自然运用：\n");
    for it in items.iter().take(40) {
        out.push_str("- ");
        out.push_str(&it.content);
        out.push('\n');
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "tangbao_memory_test_{}_{}",
            tag,
            MEM_SEQ.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&p);
        let _ = fs::create_dir_all(&p);
        p
    }

    #[test]
    fn save_dedup_delete_and_clear() {
        let dir = temp_dir("crud");
        assert!(list(&dir).is_empty());
        assert!(format_for_system_prompt(&dir).is_empty());

        let a = save(&dir, "  用户喜欢喝美式咖啡  ", "preference").unwrap();
        assert_eq!(a.content, "用户喜欢喝美式咖啡");
        assert_eq!(a.category, "preference");

        // 同内容去重
        let a2 = save(&dir, "用户喜欢喝美式咖啡", "other").unwrap();
        assert_eq!(a2.id, a.id);
        assert_eq!(list(&dir).len(), 1);

        let b = save(&dir, "家里有一只橘猫叫大橘", "family").unwrap();
        assert_eq!(list(&dir).len(), 2);

        let prompt = format_for_system_prompt(&dir);
        assert!(prompt.contains("用户喜欢喝美式咖啡"));
        assert!(prompt.contains("大橘"));

        // 按 ID 删除
        assert_eq!(delete(&dir, &b.id).unwrap(), 1);
        assert_eq!(list(&dir).len(), 1);

        // 按关键词删除
        assert_eq!(delete(&dir, "美式咖啡").unwrap(), 1);
        assert!(list(&dir).is_empty());

        save(&dir, "测试清空", "fact").unwrap();
        clear(&dir).unwrap();
        assert!(list(&dir).is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn enforces_60_item_cap_and_200_char_limit() {
        let dir = temp_dir("cap");
        let long = "汉".repeat(250);
        let item = save(&dir, &long, "fact").unwrap();
        assert_eq!(item.content.chars().count(), 200);

        for i in 0..70 {
            save(&dir, &format!("记忆条目_{}", i), "other").unwrap();
        }
        let all = list(&dir);
        assert_eq!(all.len(), MAX_ITEMS);
        let _ = fs::remove_dir_all(&dir);
    }
}
