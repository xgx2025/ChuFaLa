import { defineStore } from "pinia";
import { ref } from "vue";


export const useTokenStore = defineStore(
    'token',
    ()=>{
        const accessToken = ref('')
        const refreshToken = ref('')
        const session = ref(0)

        const setToken = (newAccessToken:string,newRefreshToken:string, renewal = false)=>{
            if (!renewal) session.value++
            accessToken.value = newAccessToken;
            refreshToken.value = newRefreshToken
        }
        const removeToken = ()=>{
            session.value++
            accessToken.value = ''
            refreshToken.value = ''
        }
        return {
            accessToken,refreshToken,session,setToken,removeToken
        }
    },
    {
        persist:{ pick: ['accessToken', 'refreshToken'] }
    }
)
