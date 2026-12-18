//! Generates the Android app's Kotlin wire models from the Rust wire types in this module.
//!
//! The Rust types are the single definition of the app ↔ daemon JSON contract. The test below
//! derives a JSON Schema from them, turns it into Moshi data classes, sealed envelopes, enums,
//! and adapter registration helpers, and fails when the file checked in under `android/` differs.
//! Run it with `UPDATE_CONTRACT_FIXTURES=1` to rewrite the file. See "Wire Contract" in
//! `docs/testing.md`.
//!
//! How a Rust definition becomes Kotlin:
//! - A struct (or untagged enum like `SendMessageResponse`) becomes a `@JsonClass(generateAdapter = true)`
//!   `data class`. Required fields have no default; `#[serde(default)]` fields get matching Kotlin defaults;
//!   `Option<T>` becomes `T? = null`.
//! - An internally tagged enum (`#[serde(tag = "type")]`) becomes a `sealed interface` with nested
//!   `@JsonClass(generateAdapter = true) data class` variants (omitting `"type"`, which Moshi's
//!   `PolymorphicJsonAdapterFactory` reads and writes automatically). Server→client envelopes listed
//!   in [`SERVER_ENVELOPES_WITH_UNKNOWN`] also emit a forward-compatible `data class Unknown(val type: String)`.
//! - A closed string enum becomes a `@JsonClass(generateAdapter = false) enum class` with `@Json(name = ...)`
//!   on every constant (required for R8 keep rules in `moshi.pro`), `val wireValue: String`, and
//!   `fromWireValue(raw)`.
//! - An open wire type (`x-open-enum` schema metadata, e.g. `DaemonUpdatePhase` and `AgentKind`)
//!   becomes a `sealed interface` with `data object` known constants, a fallback `data class` for
//!   unrecognized strings, and a reflection-free Moshi `JsonAdapter`.

use super::*;
use schemars::generate::SchemaSettings;
use schemars::{JsonSchema, SchemaGenerator};
use serde_json::{Map, Value};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fmt::Write as _;
use std::fs;
use std::path::PathBuf;

const KOTLIN_FILE: &str =
    "../android/core/data/src/main/java/com/appevol/agentsterm/data/WireModels.kt";
const KOTLIN_PACKAGE: &str = "com.appevol.agentsterm.data";

const MAX_LINE: usize = 100;

/// Server→client sealed wire envelopes that tolerate unrecognized `"type"` values via an
/// `Unknown(val type: String)` fallback variant.
const SERVER_ENVELOPES_WITH_UNKNOWN: &[&str] = &["WsServerEvent", "PtyServerControl"];

/// Closed enums that appear on cross-version responses (`DaemonUpdateStatus`) and therefore
/// register a reflection-free adapter that decodes unrecognized wire values as `null`.
const LENIENT_CLOSED_ENUMS: &[&str] = &["WhenBusy"];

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
    add::<RemindersCapabilities>(generator, field_orders);
    add::<DaemonSelfUpdateInfo>(generator, field_orders);
    add::<AgentModelsResponse>(generator, field_orders);
    add::<AgentUsageResponse>(generator, field_orders);
    add::<AgentUsageItem>(generator, field_orders);
    add::<DaemonUpdateStatus>(generator, field_orders);
    add::<DesktopStatus>(generator, field_orders);
    add::<HostHealth>(generator, field_orders);
    add::<HostHealthSample>(generator, field_orders);
    add::<HostHealthLevel>(generator, field_orders);
    add::<HostProcessInfo>(generator, field_orders);
    add::<HostHealthDetailsResponse>(generator, field_orders);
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
    add::<MessageReplyRef>(generator, field_orders);
    add::<PinnedMessageSummary>(generator, field_orders);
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
    add::<UpdateMessageRequest>(generator, field_orders);
    add::<EditMessageRequest>(generator, field_orders);
    add::<UpdateQueuedMessageRequest>(generator, field_orders);
    add::<SingleMessageResponse>(generator, field_orders);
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
    add::<LocalDateTimeEntry>(generator, field_orders);
    add::<ScheduleRule>(generator, field_orders);
    add::<ReminderSchedule>(generator, field_orders);
    add::<AlertConfig>(generator, field_orders);
    add::<NoteMediaItem>(generator, field_orders);
    add::<ReminderNote>(generator, field_orders);
    add::<ScheduledOccurrence>(generator, field_orders);
    add::<ScheduleConflict>(generator, field_orders);
    add::<CreateReminderRequest>(generator, field_orders);
    add::<UpdateReminderRequest>(generator, field_orders);
    add::<AckReminderRequest>(generator, field_orders);
    add::<AttachReminderHtmlArtifactRequest>(generator, field_orders);
    add::<CheckConflictsRequest>(generator, field_orders);
    add::<AttachTabNotesRequest>(generator, field_orders);
    add::<AckReminderHandoffRequest>(generator, field_orders);
    add::<RemindersResponse>(generator, field_orders);
    add::<SingleReminderResponse>(generator, field_orders);
    add::<DeleteReminderResponse>(generator, field_orders);
    add::<ReminderMediaResponse>(generator, field_orders);
    add::<UpcomingRemindersResponse>(generator, field_orders);
    add::<CheckConflictsResponse>(generator, field_orders);
    add::<TabNotesMutationResponse>(generator, field_orders);
    add::<AppHelloReporter>(generator, field_orders);
    add::<WsServerEvent>(generator, field_orders);
    add::<WsClientMessage>(generator, field_orders);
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

struct TaggedVariant<'a> {
    wire_tag: &'a str,
    kotlin_name: String,
    schema: &'a Value,
}

struct SealedEnvelopeSpec<'a> {
    name: &'a str,
    variants: Vec<(&'a str, String)>,
    has_unknown: bool,
}

enum DefinitionKind<'a> {
    DataClass(Vec<&'a Value>),
    SealedEnvelope(Vec<TaggedVariant<'a>>),
    ClosedEnum(Vec<&'a str>),
    OpenEnum {
        values: Vec<&'a str>,
        unknown_variant: &'a str,
    },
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

    fn classify<'a>(&self, definition: &'a Value) -> Option<DefinitionKind<'a>> {
        if let Some(open) = definition.get("x-open-enum").and_then(Value::as_object) {
            let values: Vec<&'a str> = open
                .get("values")
                .and_then(Value::as_array)
                .expect("x-open-enum.values array")
                .iter()
                .map(|v| v.as_str().expect("x-open-enum value string"))
                .collect();
            let unknown_variant = open
                .get("unknownVariant")
                .and_then(Value::as_str)
                .expect("x-open-enum.unknownVariant string");
            return Some(DefinitionKind::OpenEnum {
                values,
                unknown_variant,
            });
        }
        if let Some(items) = definition.get("enum").and_then(Value::as_array) {
            if !items.is_empty() && items.iter().all(Value::is_string) {
                let values = items.iter().filter_map(Value::as_str).collect();
                return Some(DefinitionKind::ClosedEnum(values));
            }
        }
        if definition.get("properties").is_some() {
            return Some(DefinitionKind::DataClass(vec![definition]));
        }
        if let Some(variants) = definition
            .get("oneOf")
            .or_else(|| definition.get("anyOf"))
            .and_then(Value::as_array)
        {
            if !variants.is_empty() && variants.iter().all(|v| v.get("properties").is_some()) {
                let tagged: Option<Vec<TaggedVariant<'a>>> = variants
                    .iter()
                    .map(|variant| {
                        let wire_tag = variant
                            .get("properties")?
                            .get("type")?
                            .get("const")?
                            .as_str()?;
                        Some(TaggedVariant {
                            wire_tag,
                            kotlin_name: to_pascal_case(wire_tag),
                            schema: variant,
                        })
                    })
                    .collect();
                if let Some(tagged) = tagged {
                    return Some(DefinitionKind::SealedEnvelope(tagged));
                }
                return Some(DefinitionKind::DataClass(variants.iter().collect()));
            }
        }
        if definition.get("type") == Some(&"object".into()) {
            return Some(DefinitionKind::DataClass(vec![definition]));
        }
        None
    }

    fn is_named_kotlin_type(&self, definition: &Value) -> bool {
        self.classify(definition).is_some()
    }

    /// Returns the Kotlin type of a property schema and whether it accepts `null`.
    fn kotlin_type(&self, schema: &Value) -> (String, bool) {
        // `true` (or an unconstrained metadata-only schema, e.g. `Option<serde_json::Value>`)
        // represents arbitrary JSON.
        if schema == &Value::Bool(true) || is_unconstrained_schema(schema) {
            return ("Any".to_string(), true);
        }
        if let Some(reference) = schema.get("$ref").and_then(Value::as_str) {
            let name = reference
                .strip_prefix("#/$defs/")
                .unwrap_or_else(|| panic!("unsupported $ref {reference}"));
            let definition = &self.definitions[name];
            return if self.is_named_kotlin_type(definition) {
                (name.to_string(), false)
            } else {
                self.kotlin_type(definition)
            };
        }
        if let Some(options) = schema
            .get("anyOf")
            .or_else(|| schema.get("oneOf"))
            .and_then(Value::as_array)
        {
            let non_null: Vec<&Value> = options
                .iter()
                .filter(|option| option.get("type") != Some(&"null".into()))
                .collect();
            assert!(
                non_null.len() == 1 && options.len() == 2,
                "unsupported union (only `Option<T>` is handled): {schema}"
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
            "object" => {
                if let Some(val_schema) =
                    schema.get("additionalProperties").filter(|v| v.is_object())
                {
                    let (val, val_nullable) = self.kotlin_type(val_schema);
                    let marker = if val_nullable { "?" } else { "" };
                    format!("Map<String, {val}{marker}>")
                } else {
                    panic!("unsupported JSON object without additionalProperties: {schema}");
                }
            }
            other => panic!("unsupported JSON type {other}: {schema}"),
        };
        (kotlin, nullable)
    }

    /// Formats a wire-string default value for a closed enum, open enum, or plain `String`.
    fn format_string_default(&self, kotlin_type: &str, value: &str) -> String {
        if let Some(def) = self.definitions.get(kotlin_type) {
            match self.classify(def) {
                Some(DefinitionKind::ClosedEnum(values)) => {
                    assert!(
                        values.contains(&value),
                        "default {value:?} is not a valid variant of closed enum {kotlin_type}"
                    );
                    return format!("{kotlin_type}.{}", to_screaming_snake_case(value));
                }
                Some(DefinitionKind::OpenEnum { values, .. }) => {
                    return if values.contains(&value) {
                        format!("{kotlin_type}.{}", to_pascal_case(value))
                    } else {
                        format!(
                            "{kotlin_type}.fromWireValue({})",
                            kotlin_string_literal(value)
                        )
                    };
                }
                _ => {}
            }
        }
        kotlin_string_literal(value)
    }

    /// The Kotlin default for a property serde does not require.
    fn default_value(&self, schema: &Value, kotlin_type: &str, nullable: bool) -> String {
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
                map if map.starts_with("Map<") => "emptyMap()".to_string(),
                other => panic!("no Kotlin default for an optional {other}: {schema}"),
            },
            Value::Bool(value) => value.to_string(),
            Value::String(value) => self.format_string_default(kotlin_type, value),
            Value::Number(value) => match kotlin_type {
                "Long" => format!("{value}L"),
                "Double" if value.is_f64() => value.to_string(),
                "Double" => format!("{value}.0"),
                _ => value.to_string(),
            },
            Value::Array(items) if items.is_empty() => "emptyList()".to_string(),
            Value::Object(items) if items.is_empty() && kotlin_type.starts_with("Map<") => {
                "emptyMap()".to_string()
            }
            // A struct that is itself all defaults (`#[serde(default)]` on the struct).
            Value::Object(_) => format!("{kotlin_type}()"),
            other => panic!("unsupported default {other}: {schema}"),
        }
    }

    /// Properties of a flat data class (struct or untagged union) in Rust declaration order.
    fn data_class_properties(&self, rust_name: &str, variants: &[&Value]) -> Vec<Property> {
        let is_union = variants.len() > 1;
        let field_order = self.field_orders.get(rust_name).unwrap_or_else(|| {
            panic!("{rust_name} is a wire type: add it to register_app_wire_types")
        });
        let mut properties: Vec<Property> = Vec::new();
        for variant in variants {
            let required = required_names(variant);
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
                assert_camel_case(rust_name, name);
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
                            .then(|| self.default_value(schema, &kotlin_type, nullable)),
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
                        "{rust_name}.{name} has a different type in two variants"
                    ),
                    None => properties.push(property),
                }
            }
        }
        properties
    }

    /// Properties of one internally tagged sealed-interface variant (omitting `"type"`).
    /// Required properties come first, then defaulted properties, alphabetically within each group.
    fn variant_properties(
        &self,
        parent_name: &str,
        variant_name: &str,
        variant_schema: &Value,
        shadowed_names: &HashSet<String>,
    ) -> Vec<Property> {
        let required = required_names(variant_schema);
        let mut fields: Vec<(&String, &Value)> = variant_schema["properties"]
            .as_object()
            .expect("variant properties")
            .iter()
            .filter(|(name, _)| name.as_str() != "type")
            .collect();
        fields.sort_by_key(|(name, _)| {
            let is_req = required.contains(&name.as_str());
            (!is_req, *name)
        });
        let qualified_owner = format!("{parent_name}.{variant_name}");
        fields
            .into_iter()
            .map(|(name, schema)| {
                assert_camel_case(&qualified_owner, name);
                let (raw_type, nullable) = self.kotlin_type(schema);
                let is_req = required.contains(&name.as_str());
                let raw_default =
                    (!is_req).then(|| self.default_value(schema, &raw_type, nullable));
                Property {
                    name: name.clone(),
                    kotlin_type: qualify_shadowed_type(&raw_type, shadowed_names),
                    nullable,
                    default: raw_default.map(|def| qualify_shadowed_default(&def, shadowed_names)),
                    doc: schema
                        .get("description")
                        .and_then(Value::as_str)
                        .map(str::to_string),
                }
            })
            .collect()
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
             import com.squareup.moshi.Json\n\
             import com.squareup.moshi.JsonAdapter\n\
             import com.squareup.moshi.JsonClass\n\
             import com.squareup.moshi.JsonDataException\n\
             import com.squareup.moshi.JsonReader\n\
             import com.squareup.moshi.JsonWriter\n\
             import com.squareup.moshi.Moshi\n\
             import com.squareup.moshi.Types\n\
             import com.squareup.moshi.adapters.PolymorphicJsonAdapterFactory\n",
        );

        let mut sealed_envelopes: Vec<SealedEnvelopeSpec<'_>> = Vec::new();
        let mut open_enums: Vec<&str> = Vec::new();
        let mut lenient_enums: Vec<&str> = Vec::new();

        let defs: BTreeMap<&str, &Value> = self
            .definitions
            .iter()
            .filter(|(_, definition)| self.is_named_kotlin_type(definition))
            .map(|(name, definition)| (name.as_str(), definition))
            .collect();

        for (name, definition) in defs {
            out.push('\n');
            if let Some(doc) = definition.get("description").and_then(Value::as_str) {
                out.push_str(&kdoc(doc, ""));
            }
            match self.classify(definition).expect("named definition") {
                DefinitionKind::ClosedEnum(values) => {
                    emit_closed_enum(&mut out, name, &values);
                    if LENIENT_CLOSED_ENUMS.contains(&name) {
                        lenient_enums.push(name);
                    }
                }
                DefinitionKind::OpenEnum {
                    values,
                    unknown_variant,
                } => {
                    emit_open_enum(&mut out, name, &values, unknown_variant);
                    open_enums.push(name);
                }
                DefinitionKind::DataClass(variants) => {
                    let props = self.data_class_properties(name, &variants);
                    emit_data_class(&mut out, name, &props, "", None);
                }
                DefinitionKind::SealedEnvelope(variants) => {
                    let has_unknown = SERVER_ENVELOPES_WITH_UNKNOWN.contains(&name);
                    let mut shadowed: HashSet<String> =
                        variants.iter().map(|v| v.kotlin_name.clone()).collect();
                    if has_unknown {
                        shadowed.insert("Unknown".to_string());
                    }
                    writeln!(out, "sealed interface {name} {{").unwrap();
                    let mut tag_pairs = Vec::with_capacity(variants.len());
                    for (idx, variant) in variants.iter().enumerate() {
                        if idx > 0 {
                            out.push('\n');
                        }
                        if let Some(doc) = variant.schema.get("description").and_then(Value::as_str)
                        {
                            out.push_str(&kdoc(doc, "    "));
                        }
                        let props = self.variant_properties(
                            name,
                            &variant.kotlin_name,
                            variant.schema,
                            &shadowed,
                        );
                        emit_data_class(&mut out, &variant.kotlin_name, &props, "    ", Some(name));
                        tag_pairs.push((variant.wire_tag, variant.kotlin_name.clone()));
                    }
                    if has_unknown {
                        out.push('\n');
                        out.push_str(&kdoc(
                            "Forward-compatible fallback for unrecognized `type` values sent by the daemon.",
                            "    ",
                        ));
                        writeln!(out, "    data class Unknown(val type: String) : {name}").unwrap();
                    }
                    out.push_str("}\n");
                    sealed_envelopes.push(SealedEnvelopeSpec {
                        name,
                        variants: tag_pairs,
                        has_unknown,
                    });
                }
            }
        }

        emit_raw_json_and_adapters(&mut out, &sealed_envelopes, &open_enums, &lenient_enums);
        out
    }
}

fn emit_closed_enum(out: &mut String, name: &str, values: &[&str]) {
    out.push_str("@JsonClass(generateAdapter = false)\n");
    writeln!(out, "enum class {name}(val wireValue: String) {{").unwrap();
    for (idx, wire) in values.iter().enumerate() {
        let ident = to_screaming_snake_case(wire);
        let lit = kotlin_string_literal(wire);
        let sep = if idx + 1 == values.len() { ";" } else { "," };
        writeln!(out, "    @Json(name = {lit}) {ident}({lit}){sep}").unwrap();
    }
    out.push('\n');
    out.push_str("    companion object {\n");
    let single = format!(
        "        fun fromWireValue(raw: String): {name}? = entries.firstOrNull {{ it.wireValue == raw }}"
    );
    if single.chars().count() <= MAX_LINE {
        writeln!(out, "{single}").unwrap();
    } else {
        writeln!(
            out,
            "        fun fromWireValue(raw: String): {name}? = entries.firstOrNull {{"
        )
        .unwrap();
        out.push_str("            it.wireValue == raw\n");
        out.push_str("        }\n");
    }
    out.push_str("    }\n");
    out.push_str("}\n");
}

fn emit_open_enum(out: &mut String, name: &str, values: &[&str], unknown_variant: &str) {
    writeln!(out, "sealed interface {name} {{").unwrap();
    out.push_str("    val wireValue: String\n");
    for wire in values {
        let ident = to_pascal_case(wire);
        let lit = kotlin_string_literal(wire);
        out.push('\n');
        writeln!(out, "    data object {ident} : {name} {{").unwrap();
        writeln!(out, "        override val wireValue: String = {lit}").unwrap();
        out.push_str("    }\n");
    }
    out.push('\n');
    writeln!(
        out,
        "    class {unknown_variant} internal constructor(override val wireValue: String) : {name} {{"
    )
    .unwrap();
    out.push_str("        init {\n");
    out.push_str("            require(wireValue !in KNOWN_WIRE_VALUES) {\n");
    writeln!(
        out,
        "                \"Use {name}.fromWireValue for known values: $wireValue\""
    )
    .unwrap();
    out.push_str("            }\n");
    out.push_str("        }\n");
    out.push('\n');
    out.push_str("        override fun equals(other: Any?): Boolean =\n");
    writeln!(
        out,
        "            this === other || (other is {unknown_variant} && wireValue == other.wireValue)"
    )
    .unwrap();
    out.push('\n');
    out.push_str("        override fun hashCode(): Int = wireValue.hashCode()\n");
    out.push('\n');
    writeln!(
        out,
        "        override fun toString(): String = \"{unknown_variant}(wireValue=$wireValue)\""
    )
    .unwrap();
    out.push_str("    }\n");
    out.push('\n');
    out.push_str("    companion object {\n");
    let literals: Vec<String> = values.iter().map(|w| kotlin_string_literal(w)).collect();
    let single_set = format!(
        "        private val KNOWN_WIRE_VALUES: Set<String> = setOf({})",
        literals.join(", ")
    );
    if single_set.chars().count() <= MAX_LINE {
        writeln!(out, "{single_set}").unwrap();
    } else {
        out.push_str("        private val KNOWN_WIRE_VALUES: Set<String> =\n");
        out.push_str("            setOf(\n");
        for lit in &literals {
            writeln!(out, "                {lit},").unwrap();
        }
        out.push_str("            )\n");
    }
    out.push('\n');
    writeln!(out, "        fun fromWireValue(raw: String): {name} =").unwrap();
    out.push_str("            when (raw) {\n");
    for wire in values {
        let ident = to_pascal_case(wire);
        let lit = kotlin_string_literal(wire);
        writeln!(out, "                {lit} -> {ident}").unwrap();
    }
    writeln!(out, "                else -> {unknown_variant}(raw)").unwrap();
    out.push_str("            }\n");
    out.push_str("    }\n");
    out.push_str("}\n");
}

fn emit_data_class(
    out: &mut String,
    class_name: &str,
    properties: &[Property],
    indent: &str,
    super_type: Option<&str>,
) {
    if properties.is_empty() {
        match super_type {
            Some(parent) => writeln!(out, "{indent}data object {class_name} : {parent}").unwrap(),
            None => writeln!(out, "{indent}data object {class_name}").unwrap(),
        }
        return;
    }
    writeln!(out, "{indent}@JsonClass(generateAdapter = true)").unwrap();
    writeln!(out, "{indent}data class {class_name}(").unwrap();
    let prop_indent = format!("{indent}    ");
    for property in properties {
        if let Some(doc) = &property.doc {
            out.push_str(&kdoc(doc, &prop_indent));
        }
        let marker = if property.nullable { "?" } else { "" };
        let default = property
            .default
            .as_ref()
            .map(|value| format!(" = {value}"))
            .unwrap_or_default();
        let line = format!(
            "{prop_indent}val {}: {}{marker}{default},",
            property.name, property.kotlin_type
        );
        if line.chars().count() <= MAX_LINE || property.default.is_none() {
            writeln!(out, "{line}").unwrap();
        } else {
            writeln!(
                out,
                "{prop_indent}val {}: {}{marker} =",
                property.name, property.kotlin_type
            )
            .unwrap();
            writeln!(
                out,
                "{prop_indent}    {},",
                property.default.as_deref().unwrap()
            )
            .unwrap();
        }
    }
    match super_type {
        Some(parent) => writeln!(out, "{indent}) : {parent}").unwrap(),
        None => writeln!(out, "{indent})").unwrap(),
    }
}

fn emit_raw_json_and_adapters(
    out: &mut String,
    sealed_envelopes: &[SealedEnvelopeSpec<'_>],
    open_enums: &[&str],
    lenient_enums: &[&str],
) {
    out.push('\n');
    out.push_str(&kdoc(
        "Pre-encoded JSON text embedded verbatim when serialized by Moshi.",
        "",
    ));
    out.push_str(
        "data class RawJson(val json: String) {\n\
         \x20   init {\n\
         \x20       require(json.isNotBlank()) { \"RawJson payload must not be blank\" }\n\
         \x20   }\n\
         }\n",
    );

    out.push('\n');
    out.push_str(&kdoc(
        "Registers all Moshi adapters required by the generated wire models: polymorphic factories \
         for sealed wire envelopes, reflection-free subtype-aware factories for open wire types \
         and lenient cross-version enums, and [RawJson] passthrough serialization.",
        "",
    ));
    out.push_str("fun Moshi.Builder.addWireModelAdapters(): Moshi.Builder =\n");

    let mut idx = 0usize;
    for env in sealed_envelopes {
        let prefix = if idx == 0 { "    " } else { "        ." };
        writeln!(
            out,
            "{prefix}add({}AdapterFactory())",
            lower_camel_first(env.name)
        )
        .unwrap();
        idx += 1;
    }
    for name in open_enums.iter().chain(lenient_enums.iter()) {
        let prefix = if idx == 0 { "    " } else { "        ." };
        let single = format!(
            "{prefix}add(stringWireAdapterFactory({name}::class.java, {name}::fromWireValue, {name}::wireValue))"
        );
        if single.chars().count() <= MAX_LINE {
            writeln!(out, "{single}").unwrap();
        } else {
            writeln!(out, "{prefix}add(").unwrap();
            let outer_indent = if idx == 0 { "        " } else { "            " };
            let inner_indent = format!("{outer_indent}    ");
            writeln!(out, "{outer_indent}stringWireAdapterFactory(").unwrap();
            writeln!(out, "{inner_indent}{name}::class.java,").unwrap();
            writeln!(out, "{inner_indent}{name}::fromWireValue,").unwrap();
            writeln!(out, "{inner_indent}{name}::wireValue,").unwrap();
            writeln!(out, "{outer_indent}),").unwrap();
            let close_indent = if idx == 0 { "    " } else { "        " };
            writeln!(out, "{close_indent})").unwrap();
        }
        idx += 1;
    }
    let raw_prefix = if idx == 0 { "    " } else { "        ." };
    writeln!(
        out,
        "{raw_prefix}add(RawJson::class.java, RawJsonJsonAdapter)"
    )
    .unwrap();

    out.push('\n');
    out.push_str(&kdoc(
        "Returns the base wire envelope class when [value] is a sealed wire envelope subtype, or \
         `null` otherwise. Pass this to [Moshi.adapter] when encoding so Moshi writes the \
         `\"type\"` discriminator even when the caller's static type is a concrete variant.",
        "",
    ));
    out.push_str("fun wireEnvelopeClassFor(value: Any?): Class<*>? =\n");
    out.push_str("    when (value) {\n");
    for env in sealed_envelopes {
        writeln!(out, "        is {} -> {}::class.java", env.name, env.name).unwrap();
    }
    out.push_str("        else -> null\n");
    out.push_str("    }\n");

    for env in sealed_envelopes {
        let name = env.name;
        out.push('\n');
        let fn_name = format!("{}AdapterFactory", lower_camel_first(name));
        let header = format!("private fun {fn_name}(): PolymorphicJsonAdapterFactory<{name}> =");
        if header.chars().count() <= MAX_LINE {
            writeln!(out, "{header}").unwrap();
        } else {
            writeln!(out, "private fun {fn_name}():").unwrap();
            writeln!(out, "    PolymorphicJsonAdapterFactory<{name}> =").unwrap();
        }
        writeln!(
            out,
            "    PolymorphicJsonAdapterFactory.of({name}::class.java, \"type\")"
        )
        .unwrap();
        for (wire_tag, variant_name) in &env.variants {
            let lit = kotlin_string_literal(wire_tag);
            writeln!(
                out,
                "        .withSubtype({name}.{variant_name}::class.java, {lit})"
            )
            .unwrap();
        }
        if env.has_unknown {
            writeln!(
                out,
                "        .withFallbackJsonAdapter(unknownEnvelopeAdapter({name}::Unknown))"
            )
            .unwrap();
        }
    }

    out.push_str(
        r#"
private fun <T> stringWireAdapterFactory(
    baseType: Class<T>,
    fromWire: (String) -> T?,
    toWire: (T) -> String,
): JsonAdapter.Factory {
    val adapter = stringWireAdapter(fromWire, toWire)
    return JsonAdapter.Factory { type, annotations, _ ->
        if (annotations.isEmpty() && baseType.isAssignableFrom(Types.getRawType(type))) {
            adapter
        } else {
            null
        }
    }
}

private fun <T> stringWireAdapter(
    fromWire: (String) -> T?,
    toWire: (T) -> String,
): JsonAdapter<T> =
    object : JsonAdapter<T>() {
        override fun fromJson(reader: JsonReader): T? {
            if (reader.peek() == JsonReader.Token.NULL) {
                return reader.nextNull()
            }
            return fromWire(reader.nextString())
        }

        override fun toJson(writer: JsonWriter, value: T?) {
            if (value == null) {
                writer.nullValue()
            } else {
                writer.value(toWire(value))
            }
        }
    }

private fun unknownEnvelopeAdapter(create: (String) -> Any): JsonAdapter<Any> =
    object : JsonAdapter<Any>() {
        override fun fromJson(reader: JsonReader): Any {
            var unknownType: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "type" && reader.peek() == JsonReader.Token.STRING) {
                    unknownType = reader.nextString()
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
            val resolvedType =
                unknownType
                    ?: throw JsonDataException("Expected string 'type' for unknown envelope")
            return create(resolvedType)
        }

        override fun toJson(writer: JsonWriter, value: Any?) {
            throw UnsupportedOperationException("Cannot serialize unknown envelope value: $value")
        }
    }

private object RawJsonJsonAdapter : JsonAdapter<RawJson>() {
    override fun fromJson(reader: JsonReader): RawJson? {
        if (reader.peek() == JsonReader.Token.NULL) {
            return reader.nextNull()
        }
        return RawJson(reader.nextSource().use { it.readUtf8() })
    }

    override fun toJson(writer: JsonWriter, value: RawJson?) {
        if (value == null) {
            writer.nullValue()
        } else {
            writer.valueSink().use { it.writeUtf8(value.json) }
        }
    }
}
"#,
    );
}

fn required_names(variant: &Value) -> Vec<&str> {
    variant
        .get("required")
        .and_then(Value::as_array)
        .map(|names| names.iter().filter_map(Value::as_str).collect())
        .unwrap_or_default()
}

fn is_unconstrained_schema(schema: &Value) -> bool {
    let Some(obj) = schema.as_object() else {
        return false;
    };
    !obj.contains_key("type")
        && !obj.contains_key("$ref")
        && !obj.contains_key("anyOf")
        && !obj.contains_key("oneOf")
        && !obj.contains_key("enum")
        && !obj.contains_key("const")
        && !obj.contains_key("properties")
}

fn assert_camel_case(owner: &str, name: &str) {
    assert!(
        name.chars().all(|c| c.is_ascii_alphanumeric())
            && name.starts_with(|c: char| c.is_ascii_lowercase()),
        "{owner}.{name}: JSON names must be camelCase to be Kotlin properties"
    );
}

fn kotlin_string_literal(value: &str) -> String {
    format!("{value:?}").replace('$', "\\$")
}

fn to_pascal_case(wire: &str) -> String {
    let mut out = String::new();
    for part in wire.split(['_', '-']).filter(|p| !p.is_empty()) {
        let mut chars = part.chars();
        if let Some(first) = chars.next() {
            out.extend(first.to_uppercase());
            out.push_str(chars.as_str());
        }
    }
    assert!(
        !out.is_empty(),
        "cannot convert empty wire value to PascalCase"
    );
    out
}

fn to_screaming_snake_case(wire: &str) -> String {
    let out: String = wire
        .chars()
        .map(|c| {
            if c == '-' {
                '_'
            } else {
                c.to_ascii_uppercase()
            }
        })
        .collect();
    assert!(
        !out.is_empty()
            && out
                .chars()
                .all(|c| c.is_ascii_uppercase() || c.is_ascii_digit() || c == '_'),
        "cannot convert wire value {wire:?} to Kotlin enum constant"
    );
    out
}

fn lower_camel_first(pascal: &str) -> String {
    let mut chars = pascal.chars();
    let Some(first) = chars.next() else {
        return String::new();
    };
    let mut out = String::with_capacity(pascal.len());
    out.extend(first.to_lowercase());
    out.push_str(chars.as_str());
    out
}

/// Qualifies top-level type references that would otherwise be shadowed by a sibling nested
/// variant inside a `sealed interface` (for example `WsServerEvent.TabStatus` vs `TabStatus`).
fn qualify_shadowed_type(kotlin_type: &str, shadowed: &HashSet<String>) -> String {
    if let Some(inner) = kotlin_type
        .strip_prefix("List<")
        .and_then(|s| s.strip_suffix('>'))
    {
        let (base, suffix) = match inner.strip_suffix('?') {
            Some(b) => (b, "?"),
            None => (inner, ""),
        };
        return format!("List<{}{suffix}>", qualify_shadowed_type(base, shadowed));
    }
    if shadowed.contains(kotlin_type) {
        format!("{KOTLIN_PACKAGE}.{kotlin_type}")
    } else {
        kotlin_type.to_string()
    }
}

fn qualify_shadowed_default(default: &str, shadowed: &HashSet<String>) -> String {
    if let Some((head, tail)) = default.split_once('.') {
        if shadowed.contains(head) {
            return format!("{KOTLIN_PACKAGE}.{head}.{tail}");
        }
    }
    if let Some(head) = default.strip_suffix("()") {
        if shadowed.contains(head) {
            return format!("{KOTLIN_PACKAGE}.{head}()");
        }
    }
    default.to_string()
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

/// Guards the cross-version compatibility invariant in `AGENTS.md`: `ServerInfo` and
/// `DaemonUpdateStatus` are read from older/newer daemons during self-update, so no type
/// reachable from them may use a strict closed enum (only open enums or nullable enums listed in
/// `LENIENT_CLOSED_ENUMS`).
#[test]
fn cross_version_wire_types_have_no_strict_closed_enums() {
    let emitter = Emitter::new();

    for name in SERVER_ENVELOPES_WITH_UNKNOWN {
        let def = emitter
            .definitions
            .get(*name)
            .unwrap_or_else(|| panic!("missing {name} in definitions"));
        assert!(
            matches!(
                emitter.classify(def),
                Some(DefinitionKind::SealedEnvelope(_))
            ),
            "{name} must be a sealed envelope"
        );
    }
    for name in LENIENT_CLOSED_ENUMS {
        let def = emitter
            .definitions
            .get(*name)
            .unwrap_or_else(|| panic!("missing {name} in definitions"));
        assert!(
            matches!(emitter.classify(def), Some(DefinitionKind::ClosedEnum(_))),
            "{name} must be a closed enum"
        );
    }

    fn walk_schema(
        emitter: &Emitter,
        path: &str,
        schema: &Value,
        nullable: bool,
        visited: &mut BTreeSet<String>,
    ) {
        if let Some(reference) = schema.get("$ref").and_then(Value::as_str) {
            let name = reference.strip_prefix("#/$defs/").expect("$defs ref");
            let def = &emitter.definitions[name];
            match emitter.classify(def) {
                Some(DefinitionKind::ClosedEnum(_)) => {
                    assert!(
                        nullable && LENIENT_CLOSED_ENUMS.contains(&name),
                        "cross-version field {path} uses strict closed enum {name}; \
                         use an open wire type (x-open-enum) or a nullable lenient enum instead"
                    );
                }
                Some(DefinitionKind::OpenEnum { .. }) => {}
                Some(DefinitionKind::DataClass(variants)) => {
                    if visited.insert(name.to_string()) {
                        for variant in variants {
                            if let Some(props) =
                                variant.get("properties").and_then(Value::as_object)
                            {
                                for (field, fschema) in props {
                                    walk_schema(
                                        emitter,
                                        &format!("{path}.{field}"),
                                        fschema,
                                        false,
                                        visited,
                                    );
                                }
                            }
                        }
                    }
                }
                _ => panic!("unexpected type {name} reachable from cross-version path {path}"),
            }
            return;
        }
        if let Some(options) = schema
            .get("anyOf")
            .or_else(|| schema.get("oneOf"))
            .and_then(Value::as_array)
        {
            let has_null = options
                .iter()
                .any(|o| o.get("type") == Some(&"null".into()));
            for opt in options {
                if opt.get("type") != Some(&"null".into()) {
                    walk_schema(emitter, path, opt, nullable || has_null, visited);
                }
            }
            return;
        }
        if let Some(items) = schema.get("items") {
            walk_schema(emitter, &format!("{path}[]"), items, false, visited);
        }
    }

    for root in ["ServerInfo", "DaemonUpdateStatus"] {
        let mut visited = BTreeSet::new();
        walk_schema(
            &emitter,
            root,
            &serde_json::json!({ "$ref": format!("#/$defs/{root}") }),
            false,
            &mut visited,
        );
    }
}

#[test]
fn generated_kotlin_preserves_r8_enum_annotations_and_disambiguates_shadowed_variants() {
    let generated = Emitter::new().emit();
    for closed in [
        "TabStatus",
        "MessageRole",
        "MessageStatus",
        "ToolCallStatus",
        "PermissionMode",
        "ShellMode",
        "TabSyncMode",
        "MessageSegmentType",
        "WhenBusy",
    ] {
        let needle = format!("@JsonClass(generateAdapter = false)\nenum class {closed}(");
        assert!(
            generated.contains(&needle),
            "closed enum {closed} missing @JsonClass(generateAdapter = false) for R8 keep rules"
        );
    }
    // Shadowed types and defaults inside `sealed interface WsServerEvent` must be package-qualified.
    assert!(generated.contains("val status: com.appevol.agentsterm.data.TabStatus,"));
    assert!(
        generated.contains("val throughput: List<com.appevol.agentsterm.data.ModelThroughput>,")
    );
    assert!(generated.contains(
        "val update: com.appevol.agentsterm.data.DaemonUpdateStatus =\n            com.appevol.agentsterm.data.DaemonUpdateStatus(),"
    ));
    assert!(generated.contains("fun Moshi.Builder.addWireModelAdapters(): Moshi.Builder"));
    assert!(generated.contains("fun wireEnvelopeClassFor(value: Any?): Class<*>?"));
    // Open-enum fallback constructors must be internal + guarded against known values, and
    // registered via subtype-matching factory so concrete subtypes serialize as strings.
    assert!(generated
        .contains("class Other internal constructor(override val wireValue: String) : AgentKind"));
    assert!(generated.contains(
        "class Unknown internal constructor(override val wireValue: String) : DaemonUpdatePhase"
    ));
    assert!(generated.contains("val agent: AgentKind = AgentKind.fromWireValue(\"\"),"));
    assert!(generated.contains("private fun <T> stringWireAdapterFactory("));
    assert!(generated
        .contains("throw JsonDataException(\"Expected string 'type' for unknown envelope\")"));
    assert!(generated.contains("require(json.isNotBlank())"));
    // Legacy Kotlin names must not remain.
    assert!(!generated.contains("WsServerEnvelope"));
    assert!(!generated.contains("PtyServerControlMessage"));

    // Empty-property unit variants emit `data object`, never invalid `data class Foo()`.
    let mut unit_out = String::new();
    emit_data_class(&mut unit_out, "Ping", &[], "    ", Some("SampleEnvelope"));
    assert_eq!(unit_out, "    data object Ping : SampleEnvelope\n");
}
