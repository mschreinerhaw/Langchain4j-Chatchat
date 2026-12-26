const assert=require('node:assert/strict');
const {approved}=require('./entry-auth.cjs');
const entry=new URL('https://service.invalid/login');
const policy={read:['/sso','/login','/sso?ticket=x','/sso#login']};
assert.equal(approved('/sso',entry,policy),'https://service.invalid/sso');
for(const link of ['https://elsewhere.invalid/sso','//other.invalid/sso','http://service.invalid/sso',
 'https://user@service.invalid/sso','/login','/sso?ticket=x','/sso#login','/new','javascript:void(0)'])
 assert.equal(approved(link,entry,policy),null);
console.log('PASS SSO origin, exact GET path, query, fragment and credentials');
