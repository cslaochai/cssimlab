function jhash(s){let h=0;for(const ch of s){h=(Math.imul(31,h)+ch.codePointAt(0))|0}return h}
const beds=["101-1","101-2","101-3","102-1","102-2","102-3","103-1","103-2","103-3","104-1","104-2","104-3"]
const P=["VENTILATED","SEPTIC_SHOCK","HEART_FAILURE","POST_OP","COPD","STROKE","CARDIAC_ISCHEMIA","WARD"]
for(const b of beds){const i=((jhash(b)%8)+8)%8;console.log(b, i, P[i])}
