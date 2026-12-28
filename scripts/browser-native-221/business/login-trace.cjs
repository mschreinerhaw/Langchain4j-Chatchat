// Keep only fixed reason codes. Never serialize request URLs, response text or form values.
function rejection(text){
 const input=String(text).slice(0,4096);
 if(/(?:验证码|captcha|verification code).{0,24}(?:过期|失效|expired)|expired.{0,16}(?:captcha|verification code)/i.test(input))
  return 'VERIFICATION_EXPIRED';
 if(/(?:验证码|captcha|verification code).{0,24}(?:错误|不正确|无效|失败|不匹配|invalid|incorrect|wrong)|(?:invalid|incorrect|wrong).{0,16}(?:captcha|verification code)/i.test(input))
  return 'VERIFICATION_NOT_ACCEPTED';
 if(/(?:密码|账号|password|credentials?).{0,24}(?:错误|不正确|无效|incorrect|invalid|wrong)|(?:incorrect|invalid|wrong).{0,16}(?:password|credentials?)/i.test(input))
  return 'ACCOUNT_NOT_ACCEPTED';
}

function loginTrace(entry,policy){
 let failure,blocked=false;
 return {
  track(q){
   const url=new URL(q.url());
   if(!['xhr','fetch'].includes(q.resourceType()))return;
   const path=url.pathname;
   const same=url.origin===entry.origin;
   const check=same&&path===policy.captchaCheck;
   const primary=check||same&&(path===policy.loginPost||path===policy.graphql);
   const step=same&&policy.loginSteps?.includes(path);
   return {
    denied(){if(primary||step||q.method()==='POST')blocked=true;},
    network(){if(primary||step)failure??='LOGIN_NETWORK_ERROR';},
    response(res){
     // Auxiliary session cleanup can legitimately return 401.
     if(!primary&&!step)return;
     if(res.status>=500){failure??='LOGIN_SERVICE_ERROR';return;}
     if(!primary)return;
     let parsed;
     if(res.body.length<=65536){
      try{parsed=JSON.parse(res.body.toString('utf8'));}catch{}
     }
     const message=typeof parsed==='string'?parsed:[parsed?.message,parsed?.msg,parsed?.note,parsed?.error]
       .filter(x=>typeof x==='string').join(' ');
     const reason=rejection(message);
     if(reason)failure=reason;
     else if(check&&parsed===false)failure='VERIFICATION_NOT_ACCEPTED';
     else if(res.status>=400)failure??='LOGIN_HTTP_ERROR';
    }
   };
  },
  reason(warning){
   return failure||rejection(warning)||(blocked?'LOGIN_POLICY_BLOCKED':'NOT_CONFIRMED');
  }
 };
}
module.exports={loginTrace};
