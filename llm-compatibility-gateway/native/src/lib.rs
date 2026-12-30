use napi::{Error, Result};
use napi_derive::napi;
use serde_json::json;
use symphony::{
    CallSyntax, Declared, Engine, EngineFinish, Event, Events, Input, Parser, formats,
    tagged::{Placement, Spelling},
};

fn invalid() -> Error {
    Error::from_reason("Invalid native tool stream")
}

#[napi]
pub struct Decoder {
    engine: Option<Engine>,
    calls: Vec<(String, String, bool)>,
}

#[napi]
impl Decoder {
    #[napi(constructor)]
    pub fn new(format: String, tools: String) -> Result<Self> {
        // One immutable format table per dialect. Parser state remains per choice.
        macro_rules! cached {
            ($format:expr) => {{
                static TABLE: std::sync::OnceLock<std::sync::Arc<symphony::Format>> =
                    std::sync::OnceLock::new();
                TABLE.get_or_init(|| std::sync::Arc::new($format)).clone()
            }};
        }
        let format = match format.as_str() {
            "qwen" => cached!(formats::qwen3(CallSyntax::Tagged(
                Spelling::Json,
                Placement::OwnLine
            ))),
            "qwen25" => cached!(formats::qwen2_5()),
            "qwen-json" => cached!(formats::qwen3(CallSyntax::Json)),
            "deepseek-v3" => cached!(formats::deepseek_v3()),
            "deepseek-v31" => cached!(formats::deepseek_v3_1()),
            "deepseek-v4" => cached!(formats::deepseek_v4()),
            "deepseek-v41" => cached!(formats::deepseek_v4_1()),
            "deepseek" => cached!(formats::deepseek_v3_2()),
            "glm" => cached!(formats::glm()),
            _ => return Err(invalid()),
        };
        let declarations = serde_json::from_str::<Vec<_>>(&tools).map_err(|_| invalid())?;
        let mut engine = Engine::shared(format, Declared::of(&declarations));
        engine
            .feed(
                Input::Prompt {
                    token_ids: &[],
                    text: "",
                },
                &mut Events::new(),
            )
            .map_err(|_| invalid())?;
        Ok(Self {
            engine: Some(engine),
            calls: vec![],
        })
    }

    #[napi]
    pub fn feed(&mut self, fragment: String, end: bool) -> Result<String> {
        let mut events = Events::new();
        let engine = self.engine.as_mut().ok_or_else(invalid)?;
        engine
            .feed(
                Input::Delta {
                    token_ids: &[],
                    text: &fragment,
                    spans: &[],
                },
                &mut events,
            )
            .map_err(|_| invalid())?;
        if end {
            engine
                .feed(
                    Input::End {
                        finish: EngineFinish::Stop,
                    },
                    &mut events,
                )
                .map_err(|_| invalid())?;
        }
        if end {
            self.engine = None;
        }
        let mut content = String::new();
        let mut reasoning = String::new();
        for event in events.consume() {
            match event {
                Event::Content(t) => content.push_str(&t.text),
                Event::Reasoning(t) => reasoning.push_str(&t.text),
                Event::ToolCallStart { index, name, .. }
                    if index as usize == self.calls.len() && index < 64 =>
                {
                    self.calls.push((name, String::new(), false))
                }
                Event::ToolCallArguments { index, json, .. } => self
                    .calls
                    .get_mut(index as usize)
                    .ok_or_else(invalid)?
                    .1
                    .push_str(&json),
                Event::ToolCallEnd { index, ended, .. } if ended.is_closed() => {
                    self.calls.get_mut(index as usize).ok_or_else(invalid)?.2 = true
                }
                Event::ReasoningStart
                | Event::ReasoningEnd
                | Event::Finish { .. }
                | Event::Dropped { .. } => (),
                _ => return Err(invalid()),
            }
        }
        if end && self.calls.iter().any(|c| !c.2) {
            return Err(invalid());
        }
        let calls = if end {
            std::mem::take(&mut self.calls)
        } else {
            vec![]
        };
        Ok(json!({"content":content,"reasoning":reasoning,"calls":calls}).to_string())
    }
}

// Offline benchmark only. No second parser or async runtime in the shipping addon.
#[cfg(feature = "compare")]
#[napi]
pub fn compare(format: String, chunks: Vec<String>, tools: String) -> Result<String> {
    use tool_parser::{DeepSeekDsmlParser, Glm4MoeParser, ToolParser, parsers::QwenXmlParser};
    let mut parser: Box<dyn ToolParser> = match format.as_str() {
        "qwen" => Box::new(QwenXmlParser::new()),
        "deepseek" => Box::new(DeepSeekDsmlParser::v32()),
        "glm" => Box::new(Glm4MoeParser::glm47()),
        _ => return Err(invalid()),
    };
    let tools = serde_json::from_str::<Vec<_>>(&tools).map_err(|_| invalid())?;
    let mut calls = Vec::<(String, String)>::new();
    let mut content = String::new();
    for chunk in chunks {
        let result = futures::executor::block_on(parser.parse_incremental(&chunk, &tools))
            .map_err(|_| invalid())?;
        content.push_str(&result.normal_text);
        for delta in result.calls {
            if let Some(name) = delta.name {
                calls.push((name, String::new()));
            }
            calls
                .get_mut(delta.tool_index)
                .ok_or_else(invalid)?
                .1
                .push_str(&delta.parameters);
        }
    }
    for delta in parser.get_unstreamed_tool_args().unwrap_or_default() {
        calls
            .get_mut(delta.tool_index)
            .ok_or_else(invalid)?
            .1
            .push_str(&delta.parameters);
    }
    content.push_str(&parser.take_unstreamed_normal_text());
    Ok(json!({"calls":calls,"content":content}).to_string())
}
