import { isDeepStrictEqual } from 'node:util';

const formId = /^frm_[A-Za-z0-9_-]{1,128}$/;
const invalid = (message, status = 400) => Object.assign(new Error(message), { status });
const bounded = (value, limit) => typeof value === 'string' && value.length <= limit;

function questionForm(form, sessionId) {
  if (form?.sessionID !== sessionId || form.metadata?.kind !== 'question'
      || !formId.test(form.id ?? '') || !Array.isArray(form.fields)
      || form.fields.length < 1 || form.fields.length > 12) return null;
  const fields = form.fields.map(field => {
    if (!/^q[0-9]{1,2}$/.test(field?.key ?? '') || !['string', 'multiselect'].includes(field.type)
        || field.custom !== true || !bounded(field.title, 120) || !bounded(field.description, 2000)
        || !Array.isArray(field.options) || field.options.length > 20) return null;
    const options = field.options.map(option =>
      bounded(option?.value, 256) && bounded(option?.label, 256) && bounded(option?.description, 800)
        ? {value:option.value,label:option.label,description:option.description} : null);
    return options.some(option => option === null) ? null
      : {key:field.key,title:field.title,description:field.description,type:field.type,options};
  });
  if (fields.some(field => field === null) || new Set(fields.map(field => field.key)).size !== fields.length) return null;
  return {id:form.id,fields};
}

export function openCodeQuestions(api, sessionId) {
  const base = api.sessionPath(sessionId) + '/form';
  return {
    async list(signal) {
      const {data} = await api.call(base,{signal});
      if (!Array.isArray(data)) throw invalid('Invalid OpenCode form inventory',502);
      return data.slice(0,12).map(form => questionForm(form,sessionId)).filter(Boolean);
    },
    async respond(payload,signal) {
      const {id,answer,dismiss} = payload ?? {};
      if (typeof id !== 'string' || !formId.test(id) || dismiss !== false
          || !answer || typeof answer !== 'object' || Array.isArray(answer))
        throw invalid('Invalid OpenCode question response');
      const path = base + '/' + id;
      const detail = async () => {
        try {
          const {data} = await api.call(path,{signal});
          const form = questionForm(data,sessionId);
          if (!form) throw invalid('OpenCode question unavailable',404);
          return {form,state:data.state};
        } catch (error) {
          if (error.nativeStatus === 404) throw invalid('OpenCode question is no longer available',404);
          throw error;
        }
      };
      const {form} = await detail();
      if (Object.keys(answer).length !== form.fields.length || form.fields.some(field => {
        const value = answer[field.key];
        const nonempty = item => bounded(item,2000) && item.trim().length > 0;
        return field.type === 'string' ? !nonempty(value)
          : !Array.isArray(value) || value.length < 1 || value.length > 20
            || !value.every(nonempty) || new Set(value).size !== value.length;
      })) throw invalid('Invalid OpenCode question answers');
      try {
        await api.call(path + '/reply',{method:'POST',body:{answer},signal});
      } catch (error) {
        if (error.nativeStatus === 400) throw invalid('OpenCode rejected the question answers');
        if (error.nativeStatus !== 409) throw error;
        const {state} = await detail();
        const matches = state?.status === 'answered' && isDeepStrictEqual(state.answer,answer);
        if (!matches) throw invalid('OpenCode question was already settled',409);
      }
      return {id,status:'ANSWERED'};
    },
  };
}
