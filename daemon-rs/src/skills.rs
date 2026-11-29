//! Per-message skills validation and prompt injection.
//!
//! Skills let the user activate scoped instructions for a single message (e.g. HTML Artifacts)
//! without modifying the visible chat transcript or mutating the tab's persistent system prompt.

use std::collections::HashSet;

use crate::protocol::{MessageSkill, MessageSkillInput};

pub const MAX_SKILLS_PER_MESSAGE: usize = 5;
pub const MAX_SKILL_ID_LEN: usize = 64;
pub const MAX_SKILL_NAME_CHARS: usize = 80;
pub const MAX_SKILL_INSTRUCTION_BYTES: usize = 16 * 1024;

/// Returns true iff `id` matches `^[a-z0-9][a-z0-9_-]{0,63}$`.
pub fn is_valid_skill_id(id: &str) -> bool {
    let bytes = id.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_SKILL_ID_LEN {
        return false;
    }
    let first = bytes[0];
    if !(first.is_ascii_lowercase() || first.is_ascii_digit()) {
        return false;
    }
    bytes[1..]
        .iter()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || *b == b'_' || *b == b'-')
}

fn is_valid_skill_name(name: &str) -> bool {
    !name.is_empty()
        && name.chars().count() <= MAX_SKILL_NAME_CHARS
        && !name.chars().any(char::is_control)
}

/// Validates and normalizes the `skills` list supplied on a message or interrupt request.
pub fn validate_skills(raw: &[MessageSkillInput]) -> Result<Vec<MessageSkillInput>, String> {
    if raw.len() > MAX_SKILLS_PER_MESSAGE {
        return Err(format!(
            "A message can activate at most {MAX_SKILLS_PER_MESSAGE} skills"
        ));
    }
    let mut seen = HashSet::with_capacity(raw.len());
    let mut validated = Vec::with_capacity(raw.len());
    for skill in raw {
        if !is_valid_skill_id(&skill.id) {
            return Err(format!(
                "Invalid skill id '{}': must match ^[a-z0-9][a-z0-9_-]{{0,63}}$",
                skill.id
            ));
        }
        if !seen.insert(skill.id.as_str()) {
            return Err(format!("Duplicate skill id: {}", skill.id));
        }
        let name = skill.name.trim();
        if !is_valid_skill_name(name) {
            return Err(format!(
                "Invalid skill name for '{}': must be non-empty, at most {MAX_SKILL_NAME_CHARS} characters, and contain no control characters",
                skill.id
            ));
        }
        if skill.instructions.len() > MAX_SKILL_INSTRUCTION_BYTES {
            return Err(format!(
                "Skill '{}' instructions exceed the {MAX_SKILL_INSTRUCTION_BYTES}-byte limit",
                skill.id
            ));
        }
        let instructions = skill.instructions.trim();
        if instructions.is_empty() {
            return Err(format!("Skill '{}' instructions cannot be empty", skill.id));
        }
        validated.push(MessageSkillInput {
            id: skill.id.clone(),
            name: name.to_string(),
            instructions: instructions.to_string(),
        });
    }
    Ok(validated)
}

/// Projects full skill inputs down to lightweight wire/persisted metadata (omitting instructions).
pub fn skill_summaries(skills: &[MessageSkillInput]) -> Vec<MessageSkill> {
    skills
        .iter()
        .map(|s| MessageSkill {
            id: s.id.clone(),
            name: s.name.clone(),
        })
        .collect()
}

/// Sanitizes persisted skill metadata loaded from disk.
pub fn normalize_persisted_skills(items: Vec<MessageSkill>) -> Vec<MessageSkill> {
    let mut seen = HashSet::new();
    let mut out = Vec::with_capacity(items.len().min(MAX_SKILLS_PER_MESSAGE));
    for item in items {
        let name = item.name.trim();
        if !is_valid_skill_id(&item.id) || !is_valid_skill_name(name) {
            continue;
        }
        if !seen.insert(item.id.clone()) {
            continue;
        }
        out.push(MessageSkill {
            id: item.id,
            name: name.to_string(),
        });
        if out.len() >= MAX_SKILLS_PER_MESSAGE {
            break;
        }
    }
    out
}

/// Merges skill lists from multiple combined queued messages, deduplicating by ID in first-seen
/// order and capping at [`MAX_SKILLS_PER_MESSAGE`].
pub fn merge_queued_skills(
    groups: impl IntoIterator<Item = Vec<MessageSkillInput>>,
) -> Vec<MessageSkillInput> {
    let mut seen = HashSet::new();
    let mut merged = Vec::new();
    for group in groups {
        for skill in group {
            if merged.len() >= MAX_SKILLS_PER_MESSAGE {
                return merged;
            }
            if seen.insert(skill.id.clone()) {
                merged.push(skill);
            }
        }
    }
    merged
}

fn escape_xml_attr(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '"' => out.push_str("&quot;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            other => out.push(other),
        }
    }
    out
}

/// Appends an `<active_skills>` block to the agent CLI prompt when per-message skills are active.
/// The visible chat transcript keeps only the original user text.
pub fn prompt_with_skills(prompt: &str, skills: &[MessageSkillInput]) -> String {
    if skills.is_empty() {
        return prompt.to_string();
    }
    let mut block = String::from(
        "<active_skills>\nThe user enabled the following skill(s) for this message only. Follow their instructions when fulfilling this request:",
    );
    for skill in skills {
        block.push_str(&format!(
            "\n<skill id=\"{}\" name=\"{}\">\n{}\n</skill>",
            skill.id,
            escape_xml_attr(&skill.name),
            skill.instructions.trim()
        ));
    }
    block.push_str("\n</active_skills>");
    if prompt.is_empty() {
        block
    } else {
        format!("{prompt}\n\n{block}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_skill(id: &str, name: &str, instructions: &str) -> MessageSkillInput {
        MessageSkillInput {
            id: id.to_string(),
            name: name.to_string(),
            instructions: instructions.to_string(),
        }
    }

    #[test]
    fn validates_skill_ids_strictly() {
        assert!(is_valid_skill_id("a"));
        assert!(is_valid_skill_id("0"));
        assert!(is_valid_skill_id("html-artifacts"));
        assert!(is_valid_skill_id("code_review-2"));
        assert!(is_valid_skill_id(&"a".repeat(64)));

        assert!(!is_valid_skill_id(""));
        assert!(!is_valid_skill_id(&"a".repeat(65)));
        assert!(!is_valid_skill_id("-leading-hyphen"));
        assert!(!is_valid_skill_id("_leading_underscore"));
        assert!(!is_valid_skill_id("UpperCase"));
        assert!(!is_valid_skill_id("has space"));
        assert!(!is_valid_skill_id("has.dot"));
        assert!(!is_valid_skill_id(" html-artifacts"));
    }

    #[test]
    fn validates_bounds_and_duplicates() {
        let ok = validate_skills(&[sample_skill(
            "html-artifacts",
            "  HTML Artifacts  ",
            "  Build an HTML page.  ",
        )])
        .unwrap();
        assert_eq!(ok.len(), 1);
        assert_eq!(ok[0].name, "HTML Artifacts");
        assert_eq!(ok[0].instructions, "Build an HTML page.");

        // Max 5 skills allowed; 6 rejected.
        let five: Vec<_> = (0..5)
            .map(|i| sample_skill(&format!("skill-{i}"), &format!("Skill {i}"), "Do it"))
            .collect();
        assert_eq!(validate_skills(&five).unwrap().len(), 5);
        let mut six = five;
        six.push(sample_skill("skill-5", "Skill 5", "Do it"));
        assert!(validate_skills(&six).is_err());

        // Duplicate IDs rejected.
        assert!(validate_skills(&[
            sample_skill("html-artifacts", "HTML Artifacts", "One"),
            sample_skill("html-artifacts", "HTML Artifacts 2", "Two"),
        ])
        .is_err());

        // Name bounds and control chars.
        assert!(validate_skills(&[sample_skill("ok", "   ", "Inst")]).is_err());
        assert!(validate_skills(&[sample_skill("ok", &"x".repeat(80), "Inst")]).is_ok());
        assert!(validate_skills(&[sample_skill("ok", &"x".repeat(81), "Inst")]).is_err());
        assert!(validate_skills(&[sample_skill("ok", "Bad\nName", "Inst")]).is_err());

        // Instruction bounds.
        assert!(validate_skills(&[sample_skill("ok", "Ok", "   \n\t  ")]).is_err());
        assert!(validate_skills(&[sample_skill(
            "ok",
            "Ok",
            &"a".repeat(MAX_SKILL_INSTRUCTION_BYTES)
        )])
        .is_ok());
        assert!(validate_skills(&[sample_skill(
            "ok",
            "Ok",
            &"a".repeat(MAX_SKILL_INSTRUCTION_BYTES + 1)
        )])
        .is_err());
    }

    #[test]
    fn formats_prompt_with_escaped_attributes_and_noop_when_empty() {
        assert_eq!(prompt_with_skills("hello", &[]), "hello");

        let rendered = prompt_with_skills(
            "Make a chart",
            &[sample_skill(
                "html-artifacts",
                "HTML & \"Interactive\" <Artifacts>",
                "Create a single-file HTML page.",
            )],
        );
        assert!(rendered.starts_with("Make a chart\n\n<active_skills>\n"));
        assert!(rendered.contains(
            "<skill id=\"html-artifacts\" name=\"HTML &amp; &quot;Interactive&quot; &lt;Artifacts&gt;\">\nCreate a single-file HTML page.\n</skill>"
        ));
        assert!(rendered.ends_with("\n</active_skills>"));
    }

    #[test]
    fn merges_queued_skills_deduplicating_and_capping_at_max() {
        let g1 = vec![
            sample_skill("s1", "S1", "i1"),
            sample_skill("s2", "S2", "i2"),
        ];
        let g2 = vec![
            sample_skill("s2", "S2 newer", "i2 newer"),
            sample_skill("s3", "S3", "i3"),
            sample_skill("s4", "S4", "i4"),
            sample_skill("s5", "S5", "i5"),
            sample_skill("s6", "S6", "i6"),
        ];
        let merged = merge_queued_skills([g1, g2]);
        let ids: Vec<&str> = merged.iter().map(|s| s.id.as_str()).collect();
        assert_eq!(ids, vec!["s1", "s2", "s3", "s4", "s5"]);
        assert_eq!(merged[1].instructions, "i2");
    }

    #[test]
    fn normalizes_persisted_skills() {
        let raw = vec![
            MessageSkill {
                id: "html-artifacts".to_string(),
                name: "  HTML Artifacts  ".to_string(),
            },
            MessageSkill {
                id: "html-artifacts".to_string(),
                name: "Duplicate".to_string(),
            },
            MessageSkill {
                id: "INVALID".to_string(),
                name: "Bad id".to_string(),
            },
            MessageSkill {
                id: "empty-name".to_string(),
                name: "   ".to_string(),
            },
        ];
        assert_eq!(
            normalize_persisted_skills(raw),
            vec![MessageSkill {
                id: "html-artifacts".to_string(),
                name: "HTML Artifacts".to_string(),
            }]
        );
    }
}
