export const NATIVE_EDITOR_TEXT_LIMIT=6000;

export function nativeEditorSchema(schema){
 if(!schema?.properties?.new_text)return schema;
 const bounded=structuredClone(schema);
 for(const field of ['old_text','new_text'])if(bounded.properties[field])
  bounded.properties[field].maxLength=Math.min(bounded.properties[field].maxLength??NATIVE_EDITOR_TEXT_LIMIT,NATIVE_EDITOR_TEXT_LIMIT);
 return bounded;
}
