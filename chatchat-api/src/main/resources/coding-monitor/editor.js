'use strict';

const origin = location.origin;
let view, models = [];
const host = document.getElementById('editor');

function send(type) {
 window.parent.postMessage({channel:'runtime-workbench-editor',type},origin);
}

if (typeof require !== 'function') send('unavailable');
else {
 require.config({paths:{vs:'/monitor/monaco'}});
 require(['vs/editor/editor.main'], () => send('ready'), () => send('unavailable'));
}

window.addEventListener('message', event => {
 if (event.source!==window.parent || event.origin!==origin || event.data?.channel!=='runtime-workbench-editor'
      || !window.monaco) return;
 const {type,dark,source,before,language} = event.data;
 if (type==='theme') {
  monaco.editor.setTheme(dark?'vs-dark':'vs');
  return;
 }
 if (type!=='show' || typeof source!=='string' || source.length>2*1024*1024 ||
     before!==undefined && (typeof before!=='string' || before.length>2*1024*1024)) return;
 view?.dispose();
 models.forEach(model=>model.dispose());
 models=[monaco.editor.createModel(source,language)];
 const options={readOnly:true,domReadOnly:true,automaticLayout:true,
  theme:dark?'vs-dark':'vs',minimap:{enabled:false},scrollBeyondLastLine:false,
  contextmenu:false,links:false,renderLineHighlight:'none'};
 if (before===undefined) view=monaco.editor.create(host,{...options,model:models[0]});
 else {
  models.push(monaco.editor.createModel(before,language));
  view=monaco.editor.createDiffEditor(host,{...options,originalEditable:false});
  view.setModel({original:models[1],modified:models[0]});
 }
 send('rendered');
});
