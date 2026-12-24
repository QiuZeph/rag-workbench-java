import {
  createRouter,
  createWebHistory,
  type Router,
  type RouterHistory,
  type RouteRecordRaw,
} from 'vue-router';
import WorkbenchShell from './components/WorkbenchShell.vue';
import HomePage from './pages/HomePage.vue';
import ChatPage from './pages/ChatPage.vue';
import DocsPage from './pages/DocsPage.vue';
import ReviewPage from './pages/ReviewPage.vue';
import EvalPage from './pages/EvalPage.vue';
import NotFoundPage from './pages/NotFoundPage.vue';

export const routes: RouteRecordRaw[] = [
  {
    path: '/overview',
    name: 'home',
    component: HomePage,
  },
  {
    path: '/',
    component: WorkbenchShell,
    children: [
      {
        path: '',
        redirect: '/chat',
      },
      {
        path: 'chat',
        name: 'chat',
        component: ChatPage,
      },
      {
        path: 'docs',
        name: 'docs',
        component: DocsPage,
      },
      {
        path: 'docs/:id/review',
        name: 'doc-review',
        component: ReviewPage,
      },
      {
        path: 'eval',
        name: 'eval',
        component: EvalPage,
      },
      {
        path: ':pathMatch(.*)*',
        name: 'not-found',
        component: NotFoundPage,
      },
    ],
  },
];

export function createWorkbenchRouter(history?: RouterHistory): Router {
  return createRouter({
    history: history ?? createWebHistory(),
    routes,
  });
}
