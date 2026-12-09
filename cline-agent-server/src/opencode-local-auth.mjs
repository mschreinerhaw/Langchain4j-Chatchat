import {randomBytes,timingSafeEqual} from 'node:crypto';

// One credential per isolated supervisor. This is separate from the signed broker grant.
export const openCodeLocalCredential = randomBytes(32).toString('hex');
const expected = Buffer.from('Bearer '+openCodeLocalCredential);

export function acceptsOpenCodeLocalAuthorization(value) {
 if(typeof value!=='string'||value.length!==expected.length)return false;
 const actual=Buffer.from(value);
 return actual.length===expected.length&&timingSafeEqual(expected,actual);
}
