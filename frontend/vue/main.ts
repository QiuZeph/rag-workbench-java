import { createApp } from 'vue';
import App from './App.vue';
import { createWorkbenchRouter } from './router';
import './styles.css';

const app = createApp(App);
app.use(createWorkbenchRouter());
app.mount('#app');
