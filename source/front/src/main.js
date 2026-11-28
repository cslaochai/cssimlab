import { createApp } from 'vue';
import { createPinia } from 'pinia';
import ElementPlus, { ElMessage } from 'element-plus';
import zhCn from 'element-plus/dist/locale/zh-cn.mjs';
import 'element-plus/dist/index.css';
import 'element-plus/theme-chalk/dark/css-vars.css';
import * as ElementPlusIconsVue from '@element-plus/icons-vue';
import './style.css';
import App from './App.vue';
import router from './router';

const app = createApp(App);
app.use(createPinia());
app.use(router);

// 导航失败兜底：动态导入 chunk 失效（HMR / 发版后旧缓存）时 10 秒内只自动刷新一次，
// 再次失败明确提示，不无限刷新。
const CHUNK_RELOAD_KEY = 'router:chunkReloadAt';
router.onError((err, to) => {
    console.error('[router] 导航失败', to?.fullPath ?? '', err);
    const message = String(err?.message || err || '');
    const chunkFailed = /Failed to fetch dynamically imported module|error loading dynamically imported module|Importing a module script failed|Outdated Optimize Dep/i.test(message);
    if (!chunkFailed) return;
    const lastAt = Number(sessionStorage.getItem(CHUNK_RELOAD_KEY) || 0);
    if (Date.now() - lastAt > 10000) {
        sessionStorage.setItem(CHUNK_RELOAD_KEY, String(Date.now()));
        window.location.reload();
        return;
    }
    ElMessage.error('页面资源加载失败，请手动刷新浏览器');
});

app.use(ElementPlus, { locale: zhCn });
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
    app.component(key, component);
}

app.mount('#app');
