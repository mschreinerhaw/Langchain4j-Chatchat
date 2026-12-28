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
    engine: Engine,
    calls: Vec<(String, String, bool)>,
}

#[napi]
impl Decoder {
    #[napi(constructor)]
    pub fn new(format: String, tools: String) -> Result<Self> {
        let format = match format.as_str() {
            "qwen" => formats::qwen3(CallSyntax::Tagged(Spelling::Json, Placement::OwnLine)),
            "deepseek" => formats::deepseek_v3_2(),
            "glm" => formats::glm(),
            _ => return Err(invalid()),
        };
        let declarations = serde_json::from_str::<Vec<_>>(&tools).map_err(|_| invalid())?;
        let mut engine = Engine::new(format, Declared::of(&declarations));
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
            engine,
            calls: vec![],
        })
    }

    #[napi]
    pub fn feed(&mut self, fragment: String, end: bool) -> Result<String> {
        let mut events = Events::new();
        self.engine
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
            self.engine
                .feed(
                    Input::End {
                        finish: EngineFinish::Stop,
                    },
                    &mut events,
                )
                .map_err(|_| invalid())?;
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
