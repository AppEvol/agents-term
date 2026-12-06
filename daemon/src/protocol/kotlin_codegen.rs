//! Generates the Android app's Kotlin wire models from the Rust wire types in this module.
//!
//! The Rust types are the single definition of the app ↔ daemon JSON contract. The test below
//! derives a JSON Schema from them, turns it into Moshi data classes, and fails when the file
//! checked in under `android/` differs. Run it with `UPDATE_CONTRACT_FIXTURES=1` to rewrite the
//! file. See "Wire Contract" in `docs/testing.md`.
//!
//! How a Rust field becomes a Kotlin property:
//! - A field serde requires has no default value, so the Kotlin caller must pass it.
//! - A field with `#[serde(default)]` gets the same default value in Kotlin.
//! - `#[serde(default)]` on a whole struct gives every property its `Default` value.
//! - `Option<T>` becomes `T?` and defaults to `null`.
//! - An enum whose variants are JSON objects becomes one class holding every variant's fields.
//!   A field is non-null there only when every variant requires it (the `type` tag).

use super::*;
use schemars::generate::SchemaSettings;
use schemars::{JsonSchema, SchemaGenerator};
use serde_json::{Map, Value};
use std::collections::BTreeMap;
use std::fmt::Write as _;
use std::fs;
use std::path::PathBuf;

const KOTLIN_FILE: &str =
    "../android/core/data/src/main/java/com/appevol/agentsterm/data/WireModels.kt";

const MAX_LINE: usize = 100;

/// Kotlin class names that differ from the Rust type name. These are the enums that become one
/// flat class in Kotlin, which the app names after what the class holds.
const KOTLIN_NAMES: &[(&str, &str)] = &[
    ("WsServerEvent", "WsServerEnvelope"),
    ("PtyServerControl", "PtyServerControlMessage"),
];

/// Registers a wire type the app sends or receives, and records the order of its fields.
///
/// The schema lists properties alphabetically, so the declaration order comes from the field
/// list serde hands to a deserializer. Enums have no such list.
fn add<T: JsonSchema + serde::de::DeserializeOwned>(
    generator: &mut SchemaGenerator,
    field_orders: &mut BTreeMap<String, Vec<&'static str>>,
) {
    generator.subschema_for::<T>();
    let mut fields = Vec::new();
    let _ = T::deserialize(FieldOrderProbe(&mut fields));
    field_orders.insert(T::schema_name().into_owned(), fields);
}

/// Every wire type the app uses. Types only the CLI uses (for example the `/api/app/*` and
/// trace routes) are left out.
fn register_app_wire_types(
    generator: &mut SchemaGenerator,
    field_orders: &mut BTreeMap<String, Vec<&'static str>>,
) {
    add::<ServerInfo>(generator, field_orders);
    add::<AvailableAgentInfo>(generator, field_orders);
    add::<AgentModelOption>(generator, field_orders);
    add::<AttachmentLimits>(generator, field_orders);
    add::<ArtifactCapabilities>(generator, field_orders);
    add::<SkillsCapabilities>(generator, field_orders);
    add::<PtyCapabilities>(generator, field_orders);
    add::<DaemonSelfUpdateInfo>(generator, field_orders);
    add::<AgentModelsResponse>(generator, field_orders);
    add::<AgentUsageResponse>(generator, field_orders);
    add::<AgentUsageItem>(generator, field_orders);
    add::<DaemonUpdateStatus>(generator, field_orders);
    add::<DaemonUpdateRequest>(generator, field_orders);
    add::<DaemonRollbackRequest>(generator, field_orders);
    add::<ErrorResponse>(generator, field_orders);
    add::<TabRecord>(generator, field_orders);
    add::<ClosedTabSummary>(generator, field_orders);
    add::<AgentSessionRef>(generator, field_orders);
    add::<QueuedMessage>(generator, field_orders);
    add::<MessageAttachment>(generator, field_orders);
    add::<MessageSkill>(generator, field_orders);
    add::<MessageSkillInput>(generator, field_orders);
    add::<ChatMessage>(generator, field_orders);
    add::<ToolCallItem>(generator, field_orders);
    add::<MessageSegment>(generator, field_orders);
    add::<DeniedAction>(generator, field_orders);
    add::<UsageStats>(generator, field_orders);
    add::<HtmlArtifact>(generator, field_orders);
    add::<ModelThroughput>(generator, field_orders);
    add::<CreateTabRequest>(generator, field_orders);
    add::<UpdateTabRequest>(generator, field_orders);
    add::<SendMessageRequest>(generator, field_orders);
    add::<SendMessageResponse>(generator, field_orders);
    add::<InterruptTabRequest>(generator, field_orders);
    add::<SendStdinRequest>(generator, field_orders);
    add::<TabsResponse>(generator, field_orders);
    add::<ClosedTabsResponse>(generator, field_orders);
    add::<SingleTabResponse>(generator, field_orders);
    add::<DeleteTabResponse>(generator, field_orders);
    add::<ReviveTabResponse>(generator, field_orders);
    add::<TabMessagesResponse>(generator, field_orders);
    add::<ToolCallResponse>(generator, field_orders);
    add::<ArtifactsResponse>(generator, field_orders);
    add::<SingleArtifactResponse>(generator, field_orders);
    add::<PublishArtifactGistRequest>(generator, field_orders);
    add::<PublishArtifactGistResponse>(generator, field_orders);
    add::<QueueActionResponse>(generator, field_orders);
    add::<UploadAttachmentResponse>(generator, field_orders);
    add::<FsListResponse>(generator, field_orders);
    add::<FsDirectoryEntry>(generator, field_orders);
    add::<DebugDumpUploadRequest>(generator, field_orders);
    add::<DebugDumpUploadResponse>(generator, field_orders);
    add::<WsServerEvent>(generator, field_orders);
    add::<PtyServerControl>(generator, field_orders);
    add::<PtyClientCommand>(generator, field_orders);
}

/// A deserializer that only records the field names serde asks a struct for.
struct FieldOrderProbe<'a>(&'a mut Vec<&'static str>);

impl<'de> serde::Deserializer<'de> for FieldOrderProbe<'_> {
    type Error = serde::de::value::Error;

    fn deserialize_any<V: serde::de::Visitor<'de>>(self, _: V) -> Result<V::Value, Self::Error> {
        Err(serde::de::Error::custom("field order probe"))
    }

    fn deserialize_struct<V: serde::de::Visitor<'de>>(
        self,
        _name: &'static str,
        fields: &'static [&'static str],
        _visitor: V,
    ) -> Result<V::Value, Self::Error> {
        self.0.extend(fields);
        Err(serde::de::Error::custom("field order probe"))
    }

    serde::forward_to_deserialize_any! {
        bool i8 i16 i32 i64 i128 u8 u16 u32 u64 u128 f32 f64 char str string bytes byte_buf
        option unit unit_struct newtype_struct seq tuple tuple_struct map enum identifier
        ignored_any
    }
}

/// One Kotlin constructor property.
#[derive(Debug, PartialEq)]
struct Property {
    name: String,
    /// Kotlin type without the nullability marker.
    kotlin_type: String,
    nullable: bool,
    /// Kotlin default value, or `None` when the caller must pass the property.
    default: Option<String>,
    doc: Option<String>,
}

struct Emitter {
    definitions: Map<String, Value>,
    /// Field names in declaration order, by Rust type name. Empty for enums.
    field_orders: BTreeMap<String, Vec<&'static str>>,
}

impl Emitter {
    fn new() -> Self {
        // The deserialize contract lists a field as required only when serde rejects JSON that
        // lacks it, and records each `#[serde(default)]` value.
        let mut generator = SchemaSettings::draft2020_12()
            .for_deserialize()
            .into_generator();
        let mut field_orders = BTreeMap::new();
        register_app_wire_types(&mut generator, &mut field_orders);
        Self {
            definitions: generator.take_definitions(true),
            field_orders,
        }
    }

    fn kotlin_name(rust_name: &str) -> &str {
        KOTLIN_NAMES
            .iter()
            .find(|(rust, _)| *rust == rust_name)
            .map_or(rust_name, |(_, kotlin)| kotlin)
    }

    /// The object variants of a definition: one for a struct, several for an enum. `None` for a
    /// definition that is not a class (for example a nullable string).
    fn variants<'a>(&self, definition: &'a Value) -> Option<Vec<&'a Value>> {
        if definition.get("properties").is_some() {
            return Some(vec![definition]);
        }
        let variants = definition
            .get("oneOf")
            .or_else(|| definition.get("anyOf"))?
            .as_array()?;
        variants
            .iter()
            .all(|variant| variant.get("properties").is_some())
            .then(|| variants.iter().collect())
    }

    fn is_class(&self, definition: &Value) -> bool {
        self.variants(definition).is_some() || definition.get("type") == Some(&"object".into())
    }

    /// Returns the Kotlin type of a property schema and whether it accepts `null`.
    fn kotlin_type(&self, schema: &Value) -> (String, bool) {
        // `true` is the schema of `serde_json::Value`: any JSON.
        if schema == &Value::Bool(true) {
            return ("Any".to_string(), true);
        }
        if let Some(reference) = schema.get("$ref").and_then(Value::as_str) {
            let name = reference
                .strip_prefix("#/$defs/")
                .unwrap_or_else(|| panic!("unsupported $ref {reference}"));
            let definition = &self.definitions[name];
            return if self.is_class(definition) {
                (Self::kotlin_name(name).to_string(), false)
            } else {
                self.kotlin_type(definition)
            };
        }
        if let Some(options) = schema.get("anyOf").and_then(Value::as_array) {
            let non_null: Vec<&Value> = options
                .iter()
                .filter(|option| option.get("type") != Some(&"null".into()))
                .collect();
            assert!(
                non_null.len() == 1 && options.len() == 2,
                "unsupported anyOf (only `Option<T>` is handled): {schema}"
            );
            return (self.kotlin_type(non_null[0]).0, true);
        }
        let (json_type, nullable) = match schema.get("type") {
            Some(Value::String(json_type)) => (json_type.as_str(), false),
            Some(Value::Array(types)) => {
                let non_null: Vec<&str> = types
                    .iter()
                    .filter_map(Value::as_str)
                    .filter(|json_type| *json_type != "null")
                    .collect();
                assert!(non_null.len() == 1, "unsupported type list: {schema}");
                (non_null[0], types.len() > 1)
            }
            _ => panic!("unsupported schema without a type: {schema}"),
        };
        let kotlin = match json_type {
            "string" => "String".to_string(),
            "boolean" => "Boolean".to_string(),
            "number" => "Double".to_string(),
            "integer" => match schema.get("format").and_then(Value::as_str) {
                Some("int64" | "uint64") => "Long".to_string(),
                // `usize` ("uint") counts things that fit an `Int` on the phone.
                Some("int32" | "uint32" | "uint16" | "uint8" | "uint") => "Int".to_string(),
                other => panic!("unsupported integer format {other:?}: {schema}"),
            },
            "array" => {
                let (item, item_nullable) = self.kotlin_type(&schema["items"]);
                let marker = if item_nullable { "?" } else { "" };
                format!("List<{item}{marker}>")
            }
            other => panic!("unsupported JSON type {other}: {schema}"),
        };
        (kotlin, nullable)
    }

    /// The Kotlin default for a property serde does not require.
    fn default_value(schema: &Value, kotlin_type: &str, nullable: bool) -> String {
        let fallback = Value::Null;
        let default = schema.get("default").unwrap_or(&fallback);
        match default {
            Value::Null if nullable => "null".to_string(),
            // Not required and no recorded default: serde fills in the type's empty value.
            Value::Null => match kotlin_type {
                "String" => "\"\"".to_string(),
                "Boolean" => "false".to_string(),
                "Int" => "0".to_string(),
                "Long" => "0L".to_string(),
                "Double" => "0.0".to_string(),
                list if list.starts_with("List<") => "emptyList()".to_string(),
                other => panic!("no Kotlin default for an optional {other}: {schema}"),
            },
            Value::Bool(value) => value.to_string(),
            Value::String(value) => format!("{:?}", value).replace('$', "\\$"),
            Value::Number(value) => match kotlin_type {
                "Long" => format!("{value}L"),
                "Double" if value.is_f64() => value.to_string(),
                "Double" => format!("{value}.0"),
                _ => value.to_string(),
            },
            Value::Array(items) if items.is_empty() => "emptyList()".to_string(),
            // A struct that is itself all defaults (`#[serde(default)]` on the struct).
            Value::Object(_) => format!("{kotlin_type}()"),
            other => panic!("unsupported default {other}: {schema}"),
        }
    }

    /// Properties in Rust declaration order. For an enum: variant by variant, each variant's
    /// required fields first.
    fn properties(&self, rust_name: &str, definition: &Value) -> Vec<Property> {
        let class_name = Self::kotlin_name(rust_name);
        let variants = self.variants(definition).expect("class definition");
        let is_union = variants.len() > 1;
        let field_order = self.field_orders.get(rust_name).unwrap_or_else(|| {
            panic!("{rust_name} is a wire type: add it to register_app_wire_types")
        });
        let mut properties: Vec<Property> = Vec::new();
        for variant in &variants {
            let required: Vec<&str> = variant
                .get("required")
                .and_then(Value::as_array)
                .map(|names| names.iter().filter_map(Value::as_str).collect())
                .unwrap_or_default();
            let mut fields: Vec<(&String, &Value)> = variant["properties"]
                .as_object()
                .expect("properties")
                .iter()
                .collect();
            fields.sort_by_key(|(name, _)| {
                let declared = field_order.iter().position(|field| field == name);
                let required_at = required.iter().position(|field| field == name);
                (declared, required_at.is_none(), required_at)
            });
            for (name, schema) in fields {
                assert!(
                    name.chars().all(|c| c.is_ascii_alphanumeric())
                        && name.starts_with(|c: char| c.is_ascii_lowercase()),
                    "{class_name}.{name}: JSON names must be camelCase to be Kotlin properties"
                );
                let (kotlin_type, nullable) = self.kotlin_type(schema);
                let required_everywhere = required.contains(&name.as_str())
                    && variants.iter().all(|other| {
                        other["properties"].get(name).is_some()
                            && other["required"]
                                .as_array()
                                .is_some_and(|names| names.contains(&name.as_str().into()))
                    });
                let property = if is_union && !required_everywhere {
                    Property {
                        name: name.clone(),
                        kotlin_type,
                        nullable: true,
                        default: Some("null".to_string()),
                        doc: None,
                    }
                } else {
                    Property {
                        name: name.clone(),
                        default: (!required_everywhere)
                            .then(|| Self::default_value(schema, &kotlin_type, nullable)),
                        kotlin_type,
                        nullable,
                        doc: schema
                            .get("description")
                            .and_then(Value::as_str)
                            .map(str::to_string),
                    }
                };
                match properties.iter().find(|known| known.name == *name) {
                    Some(known) => assert_eq!(
                        (&known.kotlin_type, known.nullable),
                        (&property.kotlin_type, property.nullable),
                        "{class_name}.{name} has a different type in two variants"
                    ),
                    None => properties.push(property),
                }
            }
        }
        properties
    }

    /// The `type` tag values of an internally tagged enum, in declaration order.
    fn tag_values(&self, definition: &Value) -> Vec<String> {
        self.variants(definition)
            .unwrap_or_default()
            .iter()
            .filter_map(|variant| variant["properties"]["type"]["const"].as_str())
            .map(str::to_string)
            .collect()
    }

    fn class_doc(&self, definition: &Value) -> Option<String> {
        let mut doc = definition
            .get("description")
            .and_then(Value::as_str)
            .map(str::to_string);
        let tags = self.tag_values(definition);
        if tags.len() > 1 {
            let tags: Vec<String> = tags.iter().map(|tag| format!("`{tag}`")).collect();
            let note = format!(
                "Every variant in one class: `type` is one of {}, and the properties the variant does not have are null.",
                tags.join(", ")
            );
            doc = Some(match doc {
                Some(doc) => format!("{doc}\n\n{note}"),
                None => note,
            });
        }
        doc
    }

    fn emit(&self) -> String {
        let mut out = String::new();
        out.push_str(
            "// Generated from the Rust wire types in daemon/src/protocol/. Do not edit this file.\n\
             //\n\
             // To change a wire model, edit the Rust type and regenerate this file and the JSON\n\
             // fixtures:\n\
             //\n\
             //   UPDATE_CONTRACT_FIXTURES=1 cargo test --manifest-path daemon/Cargo.toml protocol::\n\
             //\n\
             // The daemon's tests fail when this file is out of date. See \"Wire Contract\" in\n\
             // docs/testing.md.\n\
             \n\
             package com.appevol.agentsterm.data\n\
             \n\
             import com.squareup.moshi.JsonClass\n",
        );
        let classes: BTreeMap<&str, (&String, &Value)> = self
            .definitions
            .iter()
            .filter(|(_, definition)| self.is_class(definition))
            .map(|(name, definition)| (Self::kotlin_name(name), (name, definition)))
            .collect();
        for (class_name, (rust_name, definition)) in classes {
            out.push('\n');
            if let Some(doc) = self.class_doc(definition) {
                out.push_str(&kdoc(&doc, ""));
            }
            out.push_str("@JsonClass(generateAdapter = true)\n");
            writeln!(out, "data class {class_name}(").unwrap();
            for property in self.properties(rust_name, definition) {
                if let Some(doc) = &property.doc {
                    out.push_str(&kdoc(doc, "    "));
                }
                let marker = if property.nullable { "?" } else { "" };
                let default = property
                    .default
                    .map(|value| format!(" = {value}"))
                    .unwrap_or_default();
                writeln!(
                    out,
                    "    val {}: {}{marker}{default},",
                    property.name, property.kotlin_type
                )
                .unwrap();
            }
            out.push_str(")\n");
        }
        out
    }
}

/// Formats a doc comment the way ktfmt does, so the generated file passes the format check.
/// Understands paragraphs and `- ` list items.
fn kdoc(text: &str, indent: &str) -> String {
    // (starts after a blank line, is a list item, words)
    let mut blocks: Vec<(bool, bool, Vec<&str>)> = Vec::new();
    let mut after_blank = false;
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() {
            after_blank = true;
            continue;
        }
        let item = line.strip_prefix("- ");
        match blocks.last_mut() {
            Some(block) if !after_blank && item.is_none() => block.2.extend(line.split(' ')),
            _ => blocks.push((
                after_blank,
                item.is_some(),
                item.unwrap_or(line).split(' ').collect(),
            )),
        }
        after_blank = false;
    }
    if let [(_, false, words)] = blocks.as_slice() {
        let single = format!("{indent}/** {} */", words.join(" "));
        if single.chars().count() <= MAX_LINE {
            return single + "\n";
        }
    }
    let mut out = format!("{indent}/**\n");
    for (after_blank, is_item, words) in &blocks {
        if *after_blank {
            writeln!(out, "{indent} *").unwrap();
        }
        let mut prefix = format!("{indent} * {}", if *is_item { "- " } else { "" });
        let mut line = String::new();
        for word in words {
            let width = MAX_LINE - prefix.chars().count();
            if !line.is_empty() && line.chars().count() + 1 + word.chars().count() > width {
                writeln!(out, "{prefix}{line}").unwrap();
                line.clear();
                if *is_item {
                    prefix = format!("{indent} *   ");
                }
            }
            if !line.is_empty() {
                line.push(' ');
            }
            line.push_str(word);
        }
        writeln!(out, "{prefix}{line}").unwrap();
    }
    writeln!(out, "{indent} */").unwrap();
    out
}

#[test]
fn kotlin_wire_models_match_the_rust_wire_types() {
    let generated = Emitter::new().emit();
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join(KOTLIN_FILE);
    if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
        fs::write(&path, &generated).expect("write generated Kotlin wire models");
    }
    let checked_in = fs::read_to_string(&path).unwrap_or_default();
    assert!(
        checked_in == generated,
        "{} is out of date with the Rust wire types in daemon/src/protocol/.\n\
         Do not edit it by hand. Regenerate it with:\n\n    \
         UPDATE_CONTRACT_FIXTURES=1 cargo test --manifest-path daemon/Cargo.toml protocol::\n",
        path.display()
    );
}
