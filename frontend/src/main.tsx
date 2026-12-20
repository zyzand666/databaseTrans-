import React from 'react';
import ReactDOM from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';
import App from './App';
import { FontScaleProvider } from './theme/FontScaleContext';
import './styles.css';

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <FontScaleProvider>
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </FontScaleProvider>
  </React.StrictMode>
);
