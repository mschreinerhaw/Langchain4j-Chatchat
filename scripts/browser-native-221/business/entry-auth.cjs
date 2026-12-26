// Classify only public login controls. Never send links, ticket parameters, hidden fields or HTML to the model.
const label=/统一(?:身份)?(?:验证|认证|登录)|单点登[录陆]|企业登录|single[ -]?sign[ -]?on|\b(?:sso|saml|oidc|cas)\b/i;
function approved(url,entry,policy){
 let u;
 try{u=new URL(url,entry);}catch{return null;}
 if(u.origin!==entry.origin||u.username||u.password||u.search||u.hash||u.pathname.includes('%')||
    u.pathname===entry.pathname||!Array.isArray(policy.read)||!policy.read.includes(u.pathname))return null;
 return u.href;
}
async function inspect(page,entry,policy){
 const controls=await page.locator('a:visible,button:visible,[role=button]:visible,[role=link]:visible')
  .evaluateAll(nodes=>nodes.slice(0,80).map(node=>({
    name:[node.innerText,node.getAttribute('aria-label'),node.title].filter(Boolean).join(' ').slice(0,160),
    href:node.tagName==='A'?node.href:''
  })));
 const matches=controls.filter(x=>label.test(x.name));
 const link=matches.length===1&&matches[0].href?approved(matches[0].href,entry,policy):null;
 const captcha=policy.code&&await page.locator(policy.code).first().isVisible();
 return {link,info:{sso:link?'APPROVED_LINK':matches.length?'REVIEW_REQUIRED':'NO_VISIBLE_ENTRY',
    verification:captcha?'VISIBLE':policy.code?'ON_DEMAND':'NOT_CONFIGURED'}};
}
module.exports={approved,inspect};
